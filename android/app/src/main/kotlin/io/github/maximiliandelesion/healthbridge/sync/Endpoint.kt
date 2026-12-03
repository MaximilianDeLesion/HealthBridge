package io.github.maximiliandelesion.healthbridge.sync

import java.net.URI
import java.net.URLDecoder

/** Сопряжённый сервер на VPS (docs/PROTOCOL.md «Сервер на VPS»): базовый URL `https://<host>` без `/` в конце. */
data class ServerLink(val url: String, val name: String?, val token: String) {
    /** Имя хоста из [url] — для экрана и журнала. */
    val host: String get() = runCatching { URI(url).host }.getOrNull() ?: url
}

/** Активное подключение телефона: сервер в интернете или ПК в домашней сети. Одно в каждый момент. */
enum class ConnMode(val key: String, val titleRu: String) {
    SERVER("server", "Сервер"),
    PC("pc", "ПК дома");

    companion object {
        fun of(key: String?): ConnMode? = entries.firstOrNull { it.key == key }
    }
}

/** Сопряжение активного подключения: куда и с чем отправлять. */
sealed class Endpoint {
    abstract val token: String
    abstract val mode: ConnMode
    abstract val label: String
    abstract fun client(): PcClient

    val isServer: Boolean get() = mode == ConnMode.SERVER

    data class Pc(val link: PcLink) : Endpoint() {
        override val token get() = link.token
        override val mode get() = ConnMode.PC
        override val label get() = "${link.name ?: "ПК"} (${link.host}:${link.port})"
        override fun client() = PcClient(link.host, link.port, link.fp, link.token)
    }

    data class Server(val link: ServerLink) : Endpoint() {
        override val token get() = link.token
        override val mode get() = ConnMode.SERVER
        override val label get() = "${link.name ?: "сервер"} (${link.url})"
        override fun client() = PcClient.forServer(link.url, link.token)
    }
}

/**
 * Код сопряжения с сервером: `healthbridge://pair?u=https%3A%2F%2F<host>&k=<ключ>&n=<имя>&m=server`
 * (docs/PROTOCOL.md «QR-код сопряжения с сервером»). Только `https://` и имя хоста; путь отбрасывается.
 */
data class ServerPairLink(val url: String, val key: String?, val name: String?) {
    companion object {
        fun parse(text: String): ServerPairLink? {
            val q = query(text) ?: return null
            if (q["m"] != "server" && q["u"] == null) return null
            val url = q["u"]?.let(::normalizeUrl) ?: return null
            return ServerPairLink(url, q["k"]?.uppercase()?.takeIf { it.isNotBlank() }, q["n"]?.takeIf { it.isNotBlank() })
        }

        /**
         * Адрес сервера из ручного ввода или QR: `hb.example.org`, `https://hb.example.org/` → `https://hb.example.org`.
         * `http://` и прочие схемы — null: данные здоровья идут только по TLS.
         */
        fun normalizeUrl(input: String): String? {
            var t = input.trim()
            if (t.isEmpty()) return null
            if (!t.contains("://")) t = "https://$t"
            val u = runCatching { URI(t) }.getOrNull() ?: return null
            if (!u.scheme.equals("https", ignoreCase = true)) return null
            val host = u.host?.takeIf { it.isNotBlank() } ?: return null
            if (u.rawUserInfo != null) return null
            val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            return "https://" + h.lowercase() + if (u.port > 0 && u.port != 443) ":${u.port}" else ""
        }

        /** Параметры ссылки `healthbridge://pair?…`, раскодированные; null — не ссылка сопряжения. */
        internal fun query(text: String): Map<String, String>? {
            val t = text.trim()
            if (!t.startsWith("healthbridge://pair?")) return null
            return t.substringAfter('?').split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to runCatching { URLDecoder.decode(it.substring(i + 1), "UTF-8") }.getOrDefault("")
            }.toMap()
        }
    }
}

/** Что отсканировали или вставили: код ПК или код сервера. */
sealed class PairCode {
    abstract val mode: ConnMode

    data class Pc(val link: PairLink) : PairCode() {
        override val mode get() = ConnMode.PC
    }

    data class Server(val link: ServerPairLink) : PairCode() {
        override val mode get() = ConnMode.SERVER
    }

    companion object {
        fun parse(text: String): PairCode? {
            ServerPairLink.parse(text)?.let { return Server(it) }
            val q = ServerPairLink.query(text) ?: return null
            if (q["m"] == "server" || q.containsKey("u")) return null // серверный код с плохим адресом — не ПК
            return PairLink.parse(text)?.let(::Pc)
        }
    }
}
