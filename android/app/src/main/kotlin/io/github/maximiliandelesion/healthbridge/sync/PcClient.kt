package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Ответ ПК с ошибкой протокола (docs/PROTOCOL.md, «Ошибки»). */
class PcHttpException(val status: Int, val code: String, message: String) : IOException("HTTP $status $code: $message")

/** Отпечаток сертификата ПК не совпал с запомненным при сопряжении. */
class PinMismatchException(val got: String) : IOException("certificate fingerprint mismatch")

/**
 * Клиент приёмника (A-16). ПК: доверие — только по SHA-256 отпечатку сертификата (certificate pinning);
 * [pinnedFp] = null допускается лишь для GET /v1/hello при ручном сопряжении, чтобы показать отпечаток для сверки.
 * Сервер на VPS ([forServer], [baseUrl] задан): обычная проверка цепочки и имени системой Android, без закрепления —
 * сертификат Let's Encrypt меняется каждые 60–90 дней (docs/PROTOCOL.md «Сервер на VPS»).
 */
class PcClient(
    private val host: String,
    private val port: Int,
    private val pinnedFp: String?,
    private val token: String? = null,
    private val baseUrl: String? = null,
) {
    /** Отпечаток, который предъявил сервер в последнем соединении. */
    @Volatile
    var seenFingerprint: String? = null
        private set

    private val trustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("client certificates are not used")

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("no server certificate")
            val fp = fingerprint(leaf.encoded)
            seenFingerprint = fp
            if (pinnedFp != null && !fp.equals(pinnedFp, ignoreCase = true)) throw CertificateException("pin mismatch")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val ssl: SSLContext by lazy { SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), SecureRandom()) } }

    private fun url(path: String): URL {
        if (baseUrl != null) return URL(baseUrl.trimEnd('/') + path)
        val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return URL("https://$h:$port$path")
    }

    /** Один запрос. Тело больше 64 КБ сжимается gzip. Возвращает (HTTP-код, тело). */
    fun request(method: String, path: String, body: ByteArray? = null, auth: Boolean = true): Pair<Int, String> {
        val conn = url(path).openConnection() as HttpsURLConnection
        if (baseUrl == null) {
            conn.sslSocketFactory = ssl.socketFactory
            // Имя хоста не проверяется: сертификат самоподписанный, доверие — по отпечатку (см. trustManager).
            conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        }
        conn.instanceFollowRedirects = false
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.requestMethod = method
        conn.setRequestProperty("Accept", "application/json")
        if (auth && token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (body != null) {
                val gz = body.size > GZIP_THRESHOLD
                val data = if (gz) gzip(body) else body
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (gz) conn.setRequestProperty("Content-Encoding", "gzip")
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
            }
            val code = try {
                conn.responseCode
            } catch (e: javax.net.ssl.SSLHandshakeException) {
                val seen = seenFingerprint
                if (pinnedFp != null && seen != null && !seen.equals(pinnedFp, ignoreCase = true)) throw PinMismatchException(seen)
                throw e
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private inline fun <reified T> call(method: String, path: String, body: ByteArray? = null, auth: Boolean = true): T {
        val (code, text) = request(method, path, body, auth)
        if (code != 200) {
            val err = runCatching { ProtocolJson.decodeFromString<ErrorResponse>(text) }.getOrNull()
            throw PcHttpException(code, err?.error ?: "http_$code", err?.message ?: "")
        }
        return ProtocolJson.decodeFromString(text)
    }

    fun hello(): HelloResponse = call("GET", "/v1/hello")

    fun status(): PcStatus = call("GET", "/v1/status")

    /** Пробный прогон (POST /v1/dry-run): ПК проверяет и считает, ничего не сохраняет. Без повторов. */
    fun dryRun(batch: OutBatch): BatchResult =
        call("POST", "/v1/dry-run", ProtocolJson.encodeToString(batch).toByteArray())

    /** Сколько попыток понадобилось последнему [send] и его последний HTTP-код (0 — нет ответа). */
    @Volatile
    var lastAttempts: Int = 0
        private set

    @Volatile
    var lastHttp: Int = 0
        private set

    fun pair(key: String, deviceId: String, deviceName: String): PairResponse =
        call("POST", "/v1/pair", ProtocolJson.encodeToString(PairRequest(key, deviceId, deviceName)).toByteArray(), auth = false)

    /**
     * Отправляет пакет; при сбое сети или 5xx повторяет с нарастающей паузой (A-16).
     * Повтор безопасен: тот же batch_id приёмник не применяет дважды.
     */
    suspend fun send(batch: OutBatch, attempts: Int = 3, pauseMs: Long = 2_000L): BatchResult {
        val body = ProtocolJson.encodeToString(batch).toByteArray()
        var pause = pauseMs
        var last: Exception? = null
        repeat(attempts.coerceAtLeast(1)) { i ->
            lastAttempts = i + 1
            lastHttp = 0
            try {
                return call<BatchResult>("POST", "/v1/records", body).also { lastHttp = 200 }
            } catch (e: PinMismatchException) {
                throw e
            } catch (e: PcHttpException) {
                lastHttp = e.status
                if (!retryable(e.status)) throw e
                last = e
            } catch (e: IOException) {
                last = e
            }
            if (i < attempts - 1) {
                delay(pause)
                pause *= 2
            }
        }
        throw last ?: IOException("send failed")
    }

    /**
     * Проба удалённого MCP (шаг 10 для сервера): `GET /mcp` без токена. Живой MCP с OAuth отвечает 401
     * (или 400/403/405/406); 404 — маршрута нет в прокси; 5xx — MCP-сервер за прокси не запущен. 0 — нет ответа.
     */
    fun probeMcp(): Int = try {
        request("GET", "/mcp", auth = false).first
    } catch (e: IOException) {
        0
    }

    companion object {
        /** Клиент сервера на VPS: `https://<host>` и путь, сертификат проверяет система. */
        fun forServer(baseUrl: String, token: String? = null) = PcClient("", 443, null, token, baseUrl)

        /** Повторить отправку: 5xx и 429 `rate_limited` (сервер ограничил запросы — повтор позже). */
        fun retryable(status: Int): Boolean = status >= 500 || status == 429

        /** MCP на сервере отвечает и требует вход (см. [probeMcp]). */
        fun mcpAlive(status: Int): Boolean = status in setOf(400, 401, 403, 405, 406)

        const val GZIP_THRESHOLD = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 120_000

        fun fingerprint(der: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

        fun gzip(data: ByteArray): ByteArray {
            val bos = ByteArrayOutputStream(data.size / 4 + 64)
            GZIPOutputStream(bos).use { it.write(data) }
            return bos.toByteArray()
        }

        /** Отпечаток группами по 4 символа, как его печатает `healthbridge pair`. */
        fun groupFingerprint(fp: String): String = fp.lowercase().chunked(4).joinToString(" ")
    }
}

/** Данные сопряжения из ссылки healthbridge://pair?h=…&p=…&fp=…&k=…&n=… (QR-код ПК, ручная вставка). */
data class PairLink(val host: String, val port: Int, val fp: String?, val key: String?, val name: String?) {
    companion object {
        fun parse(text: String): PairLink? {
            val t = text.trim()
            if (!t.startsWith("healthbridge://pair?")) return null
            val q = t.substringAfter('?').split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.toMap()
            val host = q["h"]?.takeIf { it.isNotBlank() } ?: return null
            val port = q["p"]?.toIntOrNull() ?: 8765
            val fp = q["fp"]?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            return PairLink(host, port, fp, q["k"]?.uppercase(), q["n"])
        }
    }
}
