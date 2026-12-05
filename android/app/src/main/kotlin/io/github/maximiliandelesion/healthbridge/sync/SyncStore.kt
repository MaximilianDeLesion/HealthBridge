package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.util.UUID

/** Сопряжённый ПК (домашняя сеть, доверие по отпечатку). */
data class PcLink(val host: String, val port: Int, val fp: String, val name: String?, val token: String)

/**
 * Настройки и состояние синхронизации в SharedPreferences приложения (резервная копия отключена в манифесте).
 * Здесь только адреса ПК и сервера, токены, отметки времени и токены изменений — никаких данных здоровья.
 * Токен ПК хранится зашифрованным ключом Android Keystore ([cipher]); открытый токен прежних версий
 * переносится при первом чтении.
 */
class SyncStore(context: Context, private val cipher: TokenCipher = KeystoreCipher) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("sync", Context.MODE_PRIVATE)

    val deviceId: String
        get() = p.getString(K_DEVICE_ID, null) ?: UUID.randomUUID().toString().also { p.edit().putString(K_DEVICE_ID, it).apply() }

    var pc: PcLink?
        get() {
            val host = p.getString("pc.host", null) ?: return null
            val fp = p.getString("pc.fp", null) ?: return null
            val token = token(K_TOKEN_PLAIN, K_TOKEN_ENC) ?: return null
            return PcLink(host, p.getInt("pc.port", 8765), fp, p.getString("pc.name", null), token)
        }
        set(v) {
            val e = p.edit()
            if (v == null) {
                listOf("pc.host", "pc.port", "pc.fp", "pc.name", K_TOKEN_PLAIN, K_TOKEN_ENC).forEach { e.remove(it) }
            } else {
                e.putString("pc.host", v.host).putInt("pc.port", v.port).putString("pc.fp", v.fp).putString("pc.name", v.name)
                putToken(e, v.token, K_TOKEN_PLAIN, K_TOKEN_ENC)
            }
            e.commit()
        }

    /** Сопряжённый сервер на VPS (S10). Независим от [pc]: переключение подключения не стирает второе. */
    var server: ServerLink?
        get() {
            val url = p.getString("srv.url", null) ?: return null
            val token = token(K_SRV_TOKEN_PLAIN, K_SRV_TOKEN_ENC) ?: return null
            return ServerLink(url, p.getString("srv.name", null), token)
        }
        set(v) {
            val e = p.edit()
            if (v == null) {
                listOf("srv.url", "srv.name", K_SRV_TOKEN_PLAIN, K_SRV_TOKEN_ENC).forEach { e.remove(it) }
            } else {
                e.putString("srv.url", v.url).putString("srv.name", v.name)
                putToken(e, v.token, K_SRV_TOKEN_PLAIN, K_SRV_TOKEN_ENC)
            }
            e.commit()
        }

    /**
     * Активное подключение. Не выбиралось — ПК, если он уже сопряжён (установки до S10 работают как раньше),
     * иначе сервер.
     */
    var mode: ConnMode
        get() = ConnMode.of(p.getString("conn.mode", null)) ?: if (p.contains("pc.host")) ConnMode.PC else ConnMode.SERVER
        set(v) { p.edit().putString("conn.mode", v.key).commit() }

    /** Сопряжение активного подключения или null (не сопряжено или токен не расшифровывается). */
    val endpoint: Endpoint?
        get() = when (mode) {
            ConnMode.PC -> pc?.let(Endpoint::Pc)
            ConnMode.SERVER -> server?.let(Endpoint::Server)
        }

    /** Сервер: отправлять и через мобильный интернет (иначе — только в сети без тарификации). */
    var cellularAllowed: Boolean
        get() = p.getBoolean("srv.cellular", true)
        set(v) = p.edit().putBoolean("srv.cellular", v).apply()

    private fun token(plainKey: String, encKey: String): String? =
        when (val t = TokenMigration.resolve(p.getString(plainKey, null), p.getString(encKey, null), cipher)) {
            is TokenMigration.Outcome.Ok -> {
                if (t.reEncrypted != null) p.edit().putString(encKey, t.reEncrypted).remove(plainKey).commit()
                t.token
            }
            else -> null
        }

    private fun putToken(e: SharedPreferences.Editor, token: String, plainKey: String, encKey: String) {
        val enc = runCatching { cipher.encrypt(token) }.getOrNull()
        if (enc != null) e.putString(encKey, enc).remove(plainKey)
        else e.putString(plainKey, token).remove(encKey) // Keystore недоступен — как раньше
    }

    private fun broken(addrKey: String, plainKey: String, encKey: String): Boolean = p.getString(addrKey, null) != null &&
        TokenMigration.resolve(p.getString(plainKey, null), p.getString(encKey, null), NoReencrypt(cipher)) is TokenMigration.Outcome.Broken

    /** Адрес активного подключения есть, а токен не расшифровывается (ключ Keystore потерян): нужно сопрячь заново. */
    val tokenBroken: Boolean
        get() = when (mode) {
            ConnMode.PC -> broken("pc.host", K_TOKEN_PLAIN, K_TOKEN_ENC)
            ConnMode.SERVER -> broken("srv.url", K_SRV_TOKEN_PLAIN, K_SRV_TOKEN_ENC)
        }

    /** Токен хранится зашифрованным (для отчёта отладки). */
    val tokenEncrypted: Boolean
        get() {
            val (plain, enc) = if (mode == ConnMode.SERVER) K_SRV_TOKEN_PLAIN to K_SRV_TOKEN_ENC else K_TOKEN_PLAIN to K_TOKEN_ENC
            return p.getString(enc, null) != null && p.getString(plain, null) == null
        }

    private class NoReencrypt(private val c: TokenCipher) : TokenCipher {
        override fun encrypt(plain: String): String = throw UnsupportedOperationException()
        override fun decrypt(enc: String): String = c.decrypt(enc)
    }

    /** Попыток отправки одного пакета подряд внутри одной синхронизации (A-16), 1–10. */
    var sendAttempts: Int
        get() = p.getInt("send.attempts", RetryPolicy.DEFAULT_ATTEMPTS).coerceIn(1, RetryPolicy.MAX_ATTEMPTS)
        set(v) = p.edit().putInt("send.attempts", v.coerceIn(1, RetryPolicy.MAX_ATTEMPTS)).apply()

    /** Неудачных попыток подряд (ПК не найден / не ответил) и когда была первая и последняя — для паузы и экрана. */
    val failCount: Int get() = p.getInt("fail.count", 0)
    val failSince: Instant? get() = p.getLong("fail.since", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    val lastFailAt: Instant? get() = p.getLong("fail.last", 0L).takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    fun recordFailure(now: Instant = Instant.now()) {
        val e = p.edit().putInt("fail.count", failCount + 1).putLong("fail.last", now.toEpochMilli())
        if (failCount == 0) e.putLong("fail.since", now.toEpochMilli())
        e.apply()
    }

    fun clearFailures() {
        if (failCount == 0 && failSince == null) return
        p.edit().remove("fail.count").remove("fail.since").remove("fail.last").apply()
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

    /** 1.3.1: «Показывать статус подключения» — выключено: уведомление службы свёрнуто (канал IMPORTANCE_MIN). */
    var statusNotificationShown: Boolean
        get() = p.getBoolean("notif.status", true)
        set(v) = p.edit().putBoolean("notif.status", v).apply()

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
        private const val K_TOKEN_PLAIN = "pc.token"
        private const val K_TOKEN_ENC = "pc.token.enc"
        private const val K_SRV_TOKEN_PLAIN = "srv.token"
        private const val K_SRV_TOKEN_ENC = "srv.token.enc"
    }
}
