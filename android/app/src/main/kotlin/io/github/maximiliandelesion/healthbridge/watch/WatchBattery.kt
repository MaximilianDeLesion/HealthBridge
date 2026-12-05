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

    /**
     * Заряд с часов. Новый — сохраняется; старый или повтор (тот же момент чтения, например при открытии приложения)
     * не сохраняется, но предупреждение всё равно проверяется заново по последнему заряду (1.3.2).
     */
    fun onReading(context: Context, r: WatchReading, source: String = "часы") {
        val fresh: Boolean
        synchronized(lock) {
            val store = WatchStore(context)
            val prev = store.last
            fresh = prev == null || r.atMs > prev.atMs
            if (fresh) {
                store.last = r
                store.addPoint(WatchPoint(r.atMs, r.level, r.receivedAtMs))
                BgLog.of(context).add(SRC, "заряд ${r.level} %" + (if (r.charging) ", на зарядке" else "") + (r.reason?.let { " ($it)" } ?: "") + ", $source")
            }
            store.last?.let { applyAlert(context, store, it, if (fresh) source else "$source, повтор") }
        }
        if (fresh) _updates.value++
    }

    /**
     * Проверить предупреждение по последнему заряду без нового значения: открытие приложения, перезагрузка, обновление
     * приложения (1.3.2). Так уведомление, пропавшее не по воле пользователя, появляется снова.
     */
    fun recheck(context: Context, source: String) {
        synchronized(lock) {
            val store = WatchStore(context)
            store.last?.let { applyAlert(context, store, it, source) }
        }
        _updates.value++
    }

    /** Новая настройка: сохранить, сразу проверить последний заряд по ней, отправить порог на часы. */
    fun setSettings(context: Context, s: WatchAlertSettings) {
        synchronized(lock) {
            val store = WatchStore(context)
            val pinnedBefore = store.settings.pinned
            store.settings = s
            val r = store.last
            if (r == null) {
                if (!s.enabled) store.alertedAt = null
                BgLog.of(context).add(SRC, "настройки: заряда с часов ещё нет — проверять нечего")
            } else {
                val notified = applyAlert(context, store, r, "настройки")
                // Закрепление включили или выключили при действующем предупреждении — перевыставить его тихо, с новым видом.
                if (!notified && pinnedBefore != s.pinned && store.alertedAt != null && WatchNotifier.isVisible(context)) {
                    WatchNotifier.show(context, r, s.threshold, s.pinned, silent = true)
                    BgLog.of(context).add(SRC, "уведомление перевыставлено: " + if (s.pinned) "закреплено" else "не закреплено")
                }
            }
        }
        pushConfig(context)
        _updates.value++
    }

    /**
     * Решение по последнему заряду и запись в журнал каждой ветки «показать / не показывать» с причиной.
     * true — уведомление показано сейчас.
     */
    private fun applyAlert(context: Context, store: WatchStore, r: WatchReading, source: String): Boolean {
        val s = store.settings
        val visible = WatchNotifier.isVisible(context)
        val d = WatchAlert.decide(r.level, r.charging, s, store.alertedAt, visible, store.dismissed)
        store.alertedAt = d.alertedAt
        store.dismissed = d.dismissed
        val log = BgLog.of(context)
        if (d.cancel) WatchNotifier.cancel(context)
        if (d.notify) {
            val shown = WatchNotifier.show(context, r, s.threshold, s.pinned, silent = false)
            log.add(SRC, if (shown) "уведомление показано ($source): ${d.reason}; заряд ${r.level} %"
                else "уведомление НЕ показано ($source): уведомления приложению запрещены — ${d.reason}",
                if (shown) BgLog.Level.I else BgLog.Level.W)
            return shown
        }
        log.add(SRC, "уведомление не нужно ($source): ${d.reason}" + (if (d.cancel) ", убрано" else "") + "; заряд ${r.level} %")
        return false
    }

    /**
     * Уведомление смахнули. Закреплено и заряд всё ещё ниже порога — показать снова, без звука. Иначе — отметка
     * «смахнуто»: снова не показывать до зарядки или падения на 10 %.
     */
    fun onDismissed(context: Context) {
        synchronized(lock) {
            val store = WatchStore(context)
            val s = store.settings
            val r = store.last
            if (WatchAlert.shouldRepost(s, store.alertedAt, r) && r != null) {
                WatchNotifier.show(context, r, s.threshold, pinned = true, silent = true)
                BgLog.of(context).add(SRC, "уведомление смахнули, оно закреплено — показано снова")
            } else {
                store.dismissed = true
                BgLog.of(context).add(SRC, "уведомление смахнули — снова при падении на ${WatchAlert.REPEAT_STEP} % или после зарядки")
            }
        }
        _updates.value++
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
     * остановлено). Блокирующая — не из главного потока. Возвращает false, если Data Layer недоступен или заряда
     * там нет (тогда предупреждение проверяет [recheck]).
     */
    fun pull(context: Context): Boolean = runCatching {
        val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(WatchLink.PATH_BATTERY).build()
        val items = Tasks.await(Wearable.getDataClient(context).getDataItems(uri), 15, TimeUnit.SECONDS)
        try {
            val r = items.mapNotNull { parse(it, System.currentTimeMillis()) }.maxByOrNull { it.atMs }
            r?.let { onReading(context, it, "открытие приложения") }
            r != null
        } finally {
            items.release()
        }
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
        readings.maxByOrNull { it.atMs }?.let { WatchBattery.onReading(applicationContext, it, "часы") }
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
            .setLargeIcon(runCatching { ContextCompat.getDrawable(context, R.drawable.ic_watch_battery_large)?.toBitmap(192, 192) }.getOrNull())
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
        // Смахнули: закреплённое — показать снова; незакреплённое — запомнить, что смахнул пользователь (1.3.2).
        b.setDeleteIntent(PendingIntent.getBroadcast(
            context, 2, Intent(context, WatchAlertDismissReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        ))
        return try {
            nm.notify(ID, b.build())
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(ID)

    /** Есть ли предупреждение в шторке сейчас (его могли убрать система, обновление канала или остановка приложения). */
    fun isVisible(context: Context): Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any { it.id == ID }
    }.getOrDefault(false)
}
