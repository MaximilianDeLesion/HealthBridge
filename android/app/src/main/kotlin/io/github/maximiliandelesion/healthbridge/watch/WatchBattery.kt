package io.github.maximiliandelesion.healthbridge.watch

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.maximiliandelesion.healthbridge.MainActivity
import io.github.maximiliandelesion.healthbridge.R
import io.github.maximiliandelesion.healthbridge.work.BgLog
import io.github.maximiliandelesion.healthbridge.work.HbNotify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.TimeUnit

/**
 * Заряд часов на телефоне (S8): приём с часов, уведомление о низком заряде, настройка порога (её копия уходит на
 * часы в [WatchLink.PATH_CONFIG], чтобы часы прислали заряд сразу при переходе порога).
 */
object WatchBattery {
    private const val SRC = "часы"
    private val lock = Any()
    private val _updates = MutableStateFlow(0)
    /** Меняется при каждом новом заряде или настройке: экран перечитывает [WatchStore]. */
    val updates: StateFlow<Int> get() = _updates

    /** Новый заряд с часов. Старый или повтор (тот же момент чтения) пропускается. */
    fun onReading(context: Context, r: WatchReading) {
        synchronized(lock) {
            val store = WatchStore(context)
            val prev = store.last
            if (prev != null && r.atMs <= prev.atMs) return
            store.last = r
            store.addPoint(WatchPoint(r.atMs, r.level, r.receivedAtMs))
            applyAlert(context, store, r)
        }
        BgLog.of(context).add(SRC, "заряд ${r.level} %" + (if (r.charging) ", на зарядке" else "") + (r.reason?.let { " ($it)" } ?: ""))
        _updates.value++
    }

    /** Новая настройка: сохранить, сразу проверить последний заряд по ней, отправить порог на часы. */
    fun setSettings(context: Context, s: WatchAlertSettings) {
        synchronized(lock) {
            val store = WatchStore(context)
            val pinnedBefore = store.settings.pinned
            store.settings = s
            val notified = store.last?.let { applyAlert(context, store, it) } ?: run { if (!s.enabled) store.alertedAt = null; false }
            // Закрепление включили или выключили при действующем предупреждении — перевыставить его тихо, с новым видом.
            if (!notified && pinnedBefore != s.pinned && store.alertedAt != null) {
                val r = store.last
                if (r != null && !r.charging && r.level < s.threshold) WatchNotifier.show(context, r, s.threshold, s.pinned, silent = true)
            }
        }
        pushConfig(context)
        _updates.value++
    }

    /** true — уведомление показано (или обновлено) сейчас. */
    private fun applyAlert(context: Context, store: WatchStore, r: WatchReading): Boolean {
        val s = store.settings
        val d = WatchAlert.decide(r.level, r.charging, s, store.alertedAt)
        store.alertedAt = d.alertedAt
        if (d.cancel) WatchNotifier.cancel(context)
        if (d.notify) {
            val shown = WatchNotifier.show(context, r, s.threshold, s.pinned, silent = false)
            BgLog.of(context).add(SRC, if (shown) "уведомление: заряд ниже ${s.threshold} %" else "уведомление не показано: уведомления выключены",
                if (shown) BgLog.Level.I else BgLog.Level.W)
        }
        return d.notify
    }

    /** Уведомление смахнули. Закреплено и заряд всё ещё ниже порога — показать снова, без звука. */
    fun onDismissed(context: Context) {
        synchronized(lock) {
            val store = WatchStore(context)
            val s = store.settings
            val r = store.last
            if (WatchAlert.shouldRepost(s, store.alertedAt, r) && r != null) {
                WatchNotifier.show(context, r, s.threshold, pinned = true, silent = true)
                BgLog.of(context).add(SRC, "уведомление закреплено — показано снова")
            }
        }
    }

    /** Порог — на часы (DataItem; тот же порог повторно — не изменение, часы не будятся). */
    fun pushConfig(context: Context) {
        val t = WatchStore(context).settings.threshold
        runCatching {
            val req = PutDataMapRequest.create(WatchLink.PATH_CONFIG).apply { dataMap.putInt(WatchLink.KEY_THRESHOLD, t) }.asPutDataRequest()
            Wearable.getDataClient(context).putDataItem(req)
        }
    }

    /**
     * Забрать последний заряд из Data Layer (если служба-слушатель его пропустила, например приложение было
     * остановлено). Блокирующая — не из главного потока. Возвращает false, если Data Layer недоступен.
     */
    fun pull(context: Context): Boolean = runCatching {
        val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(WatchLink.PATH_BATTERY).build()
        val items = Tasks.await(Wearable.getDataClient(context).getDataItems(uri), 15, TimeUnit.SECONDS)
        try {
            items.mapNotNull { parse(it, System.currentTimeMillis()) }.maxByOrNull { it.atMs }?.let { onReading(context, it) }
        } finally {
            items.release()
        }
        true
    }.getOrDefault(false)

    fun parse(item: DataItem, receivedAtMs: Long): WatchReading? {
        if (item.uri.path != WatchLink.PATH_BATTERY) return null
        val m = DataMapItem.fromDataItem(item).dataMap
        val level = m.getInt(WatchLink.KEY_LEVEL, -1)
        val at = m.getLong(WatchLink.KEY_AT, 0)
        if (level !in 0..100 || at <= 0) return null
        return WatchReading(level, m.getBoolean(WatchLink.KEY_CHARGING, false), at, receivedAtMs, m.getString(WatchLink.KEY_REASON))
    }
}

/** Служба Play services будит приложение, когда часы записали новый заряд ([WatchLink.PATH_BATTERY]). */
class WatchListenerService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        val now = System.currentTimeMillis()
        val readings = events.filter { it.type == DataEvent.TYPE_CHANGED }.mapNotNull { WatchBattery.parse(it.dataItem, now) }
        readings.maxByOrNull { it.atMs }?.let { WatchBattery.onReading(applicationContext, it) }
    }
}

/** Смахнули уведомление о заряде (setDeleteIntent): закреплённое показывается снова ([WatchBattery.onDismissed]). */
class WatchAlertDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WatchBattery.onDismissed(context.applicationContext)
    }
}

/**
 * Уведомление в шторке: «Часы: заряд 18 %». Свой канал с высокой важностью ([HbNotify.CH_WATCH]) и своя группа —
 * отдельно от уведомления службы. Свой значок: батарейка с низким зарядом. На часы его дублирует Galaxy Wearable
 * (если уведомления HealthBridge там разрешены) — своей пересылки на часы нет.
 */
object WatchNotifier {
    private const val ID = 28

    /**
     * [pinned] — закреплено: ongoing и повтор после смахивания (на Android 14+ ongoing всё равно смахивается).
     * [silent] — перевыставить без звука и вибрации (повтор после смахивания, смена закрепления).
     * false — уведомления приложению запрещены (Android 13+: разрешение не дано).
     */
    fun show(context: Context, r: WatchReading, threshold: Int, pinned: Boolean, silent: Boolean): Boolean {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return false
        HbNotify.ensureChannels(context)
        val open = PendingIntent.getActivity(context, 1, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(context, HbNotify.CH_WATCH)
            .setSmallIcon(R.drawable.ic_stat_watch_battery)
            .setLargeIcon(ContextCompat.getDrawable(context, R.drawable.ic_watch_battery_large)?.toBitmap(192, 192))
            .setColor(0xFFC4283A.toInt())
            .setContentTitle("Часы: заряд ${r.level} %")
            .setContentText("Ниже порога $threshold %. Поставьте часы на зарядку.")
            .setWhen(r.atMs)
            .setShowWhen(true)
            .setContentIntent(open)
            .setAutoCancel(!pinned)
            .setOngoing(pinned)
            .setSilent(silent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setGroup(HbNotify.GROUP_WATCH)
        if (pinned) {
            val again = PendingIntent.getBroadcast(
                context, 2, Intent(context, WatchAlertDismissReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            b.setDeleteIntent(again)
        }
        return try {
            nm.notify(ID, b.build())
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(ID)
}
