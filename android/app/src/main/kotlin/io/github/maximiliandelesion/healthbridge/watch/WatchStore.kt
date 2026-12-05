package io.github.maximiliandelesion.healthbridge.watch

import android.content.Context
import android.content.SharedPreferences

/** Точка истории заряда часов для ПК (ряд `watch_battery`, docs/PROTOCOL.md). */
data class WatchPoint(val atMs: Long, val level: Int, val receivedAtMs: Long)

/** Последний заряд часов, настройка предупреждения и история для ПК (SharedPreferences «watch_battery»). */
class WatchStore(private val p: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("watch_battery", Context.MODE_PRIVATE))

    var last: WatchReading?
        get() = if (!p.contains("level")) null else WatchReading(
            p.getInt("level", 0), p.getBoolean("charging", false), p.getLong("at", 0), p.getLong("received", 0), p.getString("reason", null),
        )
        set(v) {
            val e = p.edit()
            if (v == null) e.remove("level").remove("charging").remove("at").remove("received").remove("reason")
            else e.putInt("level", v.level).putBoolean("charging", v.charging).putLong("at", v.atMs)
                .putLong("received", v.receivedAtMs).putString("reason", v.reason)
            e.apply()
        }

    var settings: WatchAlertSettings
        get() = WatchAlertSettings(
            p.getBoolean("alert", true),
            p.getInt("threshold", WatchAlertSettings.DEFAULT_THRESHOLD),
            p.getBoolean("repeat", true),
            p.getBoolean("pinned", false),
        )
        set(v) = p.edit().putBoolean("alert", v.enabled).putInt("threshold", v.threshold).putBoolean("repeat", v.repeat)
            .putBoolean("pinned", v.pinned).apply()

    /** Заряд, при котором последний раз показали уведомление; null — предупреждения сейчас нет. */
    var alertedAt: Int?
        get() = if (p.contains("alerted_at")) p.getInt("alerted_at", 0) else null
        set(v) = p.edit().apply { if (v == null) remove("alerted_at") else putInt("alerted_at", v) }.apply()

    /** 1.3.2: пользователь смахнул предупреждение — не показывать снова до зарядки или падения на 10 %. */
    var dismissed: Boolean
        get() = p.getBoolean("dismissed", false)
        set(v) = p.edit().putBoolean("dismissed", v).apply()

    /** Разрешение на уведомления для предупреждения о часах уже спрашивали (Android 13+). */
    var notificationsAsked: Boolean
        get() = p.getBoolean("notifications_asked", false)
        set(v) = p.edit().putBoolean("notifications_asked", v).apply()

    /** История заряда, которая ещё может уйти на ПК (последние [MAX_POINTS] точек). */
    var points: List<WatchPoint>
        get() = decode(p.getString("points", null))
        set(v) = p.edit().putString("points", encode(v.takeLast(MAX_POINTS))).apply()

    fun addPoint(pt: WatchPoint) {
        points = (points + pt).sortedBy { it.receivedAtMs }
    }

    companion object {
        const val MAX_POINTS = 2000

        fun encode(pts: List<WatchPoint>): String = pts.joinToString(";") { "${it.atMs},${it.level},${it.receivedAtMs}" }

        fun decode(s: String?): List<WatchPoint> = s.orEmpty().split(';').mapNotNull { part ->
            val f = part.split(',')
            if (f.size != 3) return@mapNotNull null
            val at = f[0].toLongOrNull() ?: return@mapNotNull null
            val level = f[1].toIntOrNull() ?: return@mapNotNull null
            val recv = f[2].toLongOrNull() ?: return@mapNotNull null
            WatchPoint(at, level, recv)
        }
    }
}
