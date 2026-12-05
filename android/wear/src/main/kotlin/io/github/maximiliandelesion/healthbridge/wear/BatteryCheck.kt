package io.github.maximiliandelesion.healthbridge.wear

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import java.util.concurrent.TimeUnit

/** Последняя отправка и порог, известный часам (SharedPreferences «watch»). */
class WearStore(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("watch", Context.MODE_PRIVATE)

    var lastSent: BatteryReading?
        get() = if (!p.contains("sent_level")) null
        else BatteryReading(p.getInt("sent_level", 0), p.getBoolean("sent_charging", false), p.getLong("sent_at", 0))
        set(v) {
            val e = p.edit()
            if (v == null) e.remove("sent_level").remove("sent_charging").remove("sent_at")
            else e.putInt("sent_level", v.level).putBoolean("sent_charging", v.charging).putLong("sent_at", v.atMs)
            e.apply()
        }

    var lastReason: String?
        get() = p.getString("sent_reason", null)
        set(v) = p.edit().putString("sent_reason", v).apply()

    /** Порог с телефона; пока телефон его не прислал — [SendPolicy.DEFAULT_THRESHOLD]. */
    var threshold: Int
        get() = p.getInt("threshold", SendPolicy.DEFAULT_THRESHOLD)
        set(v) = p.edit().putInt("threshold", v).apply()

    /** Код последней ошибки отправки (для экрана часов), null — ошибок не было. */
    var lastError: String?
        get() = p.getString("error", null)
        set(v) = p.edit().putString("error", v).apply()
}

/** Итог проверки: прочитанный заряд и причина отправки (null — отправлять было незачем). */
data class CheckResult(val reading: BatteryReading?, val sent: SendReason?, val error: String? = null)

/**
 * Одна проверка: прочитать заряд, решить по [SendPolicy], при необходимости записать DataItem [WearLink.PATH_BATTERY].
 * Блокирующая: звать не из главного потока (Worker или фоновый поток экрана).
 */
object BatteryCheck {
    private const val TAG = "HbWatch"
    private const val TIMEOUT_S = 20L

    fun read(context: Context): BatteryReading? {
        // ACTION_BATTERY_CHANGED — «липкая» рассылка: registerReceiver(null, …) просто отдаёт последнее значение.
        val i: Intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return null
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return BatteryReading((level * 100 + scale / 2) / scale, plugged != 0, System.currentTimeMillis())
    }

    fun run(context: Context, force: Boolean): CheckResult {
        val store = WearStore(context)
        val now = read(context) ?: return CheckResult(null, null, "battery_unavailable")
        val threshold = runCatching { readThreshold(context) }.getOrNull()?.also { store.threshold = it } ?: store.threshold
        val reason = SendPolicy.decide(store.lastSent, now, threshold, force) ?: return CheckResult(now, null)
        return try {
            val req = PutDataMapRequest.create(WearLink.PATH_BATTERY).apply {
                dataMap.putInt(WearLink.KEY_LEVEL, now.level)
                dataMap.putBoolean(WearLink.KEY_CHARGING, now.charging)
                dataMap.putLong(WearLink.KEY_AT, now.atMs) // время в DataItem: каждая отправка — изменение, телефон её получит
                dataMap.putString(WearLink.KEY_REASON, reason.code)
            }.asPutDataRequest().setUrgent()
            Tasks.await(Wearable.getDataClient(context).putDataItem(req), TIMEOUT_S, TimeUnit.SECONDS)
            store.lastSent = now
            store.lastReason = reason.code
            store.lastError = null
            Log.i(TAG, "sent reason=${reason.code}")
            CheckResult(now, reason)
        } catch (e: Exception) {
            val code = e.javaClass.simpleName
            store.lastError = code
            Log.w(TAG, "send failed: $code")
            CheckResult(now, null, code)
        }
    }

    /** Порог предупреждения, который телефон записал в [WearLink.PATH_CONFIG] (данные со всех узлов). */
    private fun readThreshold(context: Context): Int? {
        val uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(WearLink.PATH_CONFIG).build()
        val items = Tasks.await(Wearable.getDataClient(context).getDataItems(uri), TIMEOUT_S, TimeUnit.SECONDS)
        try {
            return items.map { DataMapItem.fromDataItem(it).dataMap.getInt(WearLink.KEY_THRESHOLD, -1) }
                .firstOrNull { it in 1..99 }
        } finally {
            items.release()
        }
    }

    /** Есть ли сейчас связь с телефоном (для экрана часов; отправка работает и без неё — Data Layer доставит позже). */
    fun phoneConnected(context: Context): Boolean? = runCatching {
        Tasks.await(Wearable.getNodeClient(context).connectedNodes, TIMEOUT_S, TimeUnit.SECONDS).isNotEmpty()
    }.getOrNull()
}
