package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.util.UUID

/** Сопряжённый ПК. */
data class PcLink(val host: String, val port: Int, val fp: String, val name: String?, val token: String)

/**
 * Настройки и состояние синхронизации в SharedPreferences приложения (резервная копия отключена в манифесте).
 * Здесь только адрес ПК, токен, отметки времени и токены изменений — никаких данных здоровья.
 */
class SyncStore(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("sync", Context.MODE_PRIVATE)

    val deviceId: String
        get() = p.getString(K_DEVICE_ID, null) ?: UUID.randomUUID().toString().also { p.edit().putString(K_DEVICE_ID, it).apply() }

    var pc: PcLink?
        get() {
            val host = p.getString("pc.host", null) ?: return null
            val fp = p.getString("pc.fp", null) ?: return null
            val token = p.getString("pc.token", null) ?: return null
            return PcLink(host, p.getInt("pc.port", 8765), fp, p.getString("pc.name", null), token)
        }
        set(v) {
            val e = p.edit()
            if (v == null) {
                listOf("pc.host", "pc.port", "pc.fp", "pc.name", "pc.token").forEach { e.remove(it) }
            } else {
                e.putString("pc.host", v.host).putInt("pc.port", v.port).putString("pc.fp", v.fp)
                    .putString("pc.name", v.name).putString("pc.token", v.token)
            }
            e.apply()
        }

    /** Последний введённый адрес (для формы сопряжения). */
    var lastHost: String
        get() = p.getString("form.host", "") ?: ""
        set(v) = p.edit().putString("form.host", v).apply()

    var lastPort: Int
        get() = p.getInt("form.port", 8765)
        set(v) = p.edit().putInt("form.port", v).apply()

    /** Глубина первой загрузки, дней (A-8). */
    var days: Int
        get() = p.getInt("days", DEFAULT_DAYS)
        set(v) = p.edit().putInt("days", v.coerceIn(1, 3650)).apply()

    fun lastSync(key: String): Instant? = p.getLong("last.$key", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    fun setLastSync(key: String, t: Instant) = p.edit().putLong("last.$key", t.toEpochMilli()).apply()

    /** Забыть отметку и токен изменений типа: следующая синхронизация прочитает его окно целиком. */
    fun clearLastSync(key: String) = p.edit().remove("last.$key").remove("hctoken.$key").apply()

    /** Автосинхронизация в фоне (A-10): при подключении к Wi-Fi и раз в час. */
    var autoEnabled: Boolean
        get() = p.getBoolean("auto.enabled", true)
        set(v) = p.edit().putBoolean("auto.enabled", v).apply()

    /** «Синхронизировать в фоне надёжно»: служба переднего плана с уведомлением (SyncService). */
    var reliableEnabled: Boolean
        get() = p.getBoolean("auto.reliable", true)
        set(v) = p.edit().putBoolean("auto.reliable", v).apply()

    /** Разрешение на уведомления уже спрашивали (один раз). */
    var notificationsAsked: Boolean
        get() = p.getBoolean("notif.asked", false)
        set(v) = p.edit().putBoolean("notif.asked", v).apply()

    /** Итог последней фоновой попытки: время и короткий текст (без значений здоровья). */
    var autoStatus: String?
        get() = p.getString("auto.status", null)
        set(v) = p.edit().putString("auto.status", v).apply()

    /** Когда последний раз пришло событие «Wi-Fi подключён» (слушатель сети) — для диагностики на экране. */
    var wifiEventAt: Instant?
        get() = p.getLong("wifi.at", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        set(v) = p.edit().putLong("wifi.at", v?.toEpochMilli() ?: 0L).apply()

    /** Последняя синхронизация без ошибок (любым путём) — чтобы не запускать фоновую сразу после неё. */
    var lastOkAt: Instant?
        get() = p.getLong("ok.at", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        set(v) = p.edit().putLong("ok.at", v?.toEpochMilli() ?: 0L).apply()

    fun lastReconcile(key: String): Instant? = p.getLong("reconcile.$key", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    fun setLastReconcile(key: String, t: Instant) = p.edit().putLong("reconcile.$key", t.toEpochMilli()).apply()

    fun hcToken(key: String): String? = p.getString("hctoken.$key", null)

    fun setHcToken(key: String, token: String?) = p.edit().apply { if (token == null) remove("hctoken.$key") else putString("hctoken.$key", token) }.apply()

    var lastSummary: String?
        get() = p.getString("summary", null)
        set(v) = p.edit().putString("summary", v).apply()

    /** Забыть отметки синхронизации: следующая синхронизация снова загрузит [days] дней. */
    fun resetSyncState() {
        val e = p.edit()
        p.all.keys.filter { it.startsWith("last.") || it.startsWith("hctoken.") || it.startsWith("reconcile.") }.forEach { e.remove(it) }
        e.remove("summary").apply()
    }

    companion object {
        const val DEFAULT_DAYS = 30
        private const val K_DEVICE_ID = "device_id"
    }
}
