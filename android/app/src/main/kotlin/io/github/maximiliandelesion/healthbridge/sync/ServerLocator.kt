package io.github.maximiliandelesion.healthbridge.sync

import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

sealed class ServerLocated {
    data class Found(val hello: HelloResponse) : ServerLocated()

    /** [kind] — dns, tls, timeout, rate_limited, http, network; [http] — код ответа, если был. */
    data class NotFound(val kind: String, val reason: String, val http: Int = 0) : ServerLocated()
}

/**
 * Связь с сервером на VPS (docs/PROTOCOL.md «Выбор подключения на телефоне»): без mDNS — сразу `GET /v1/hello`
 * по адресу из QR-кода; сертификат проверяет система. Ошибка разбирается по причине для шага 5 экрана отладки.
 */
class ServerLocator(
    private val hello: (ServerLink) -> HelloResponse = { PcClient.forServer(it.url, it.token).hello() },
) {
    fun locate(link: ServerLink): ServerLocated = try {
        ServerLocated.Found(hello(link))
    } catch (e: IOException) {
        Log.i(TAG, "server hello failed: ${e.javaClass.simpleName}")
        classify(e)
    }

    companion object {
        private const val TAG = "HealthBridgeLocate"
        const val DNS = "Имя сервера не находится в DNS: проверьте адрес сервера и интернет на телефоне."
        const val TLS = "Сертификат сервера не прошёл проверку системой: он просрочен, выдан на другое имя или прокси на сервере " +
            "ещё не получил сертификат Let's Encrypt. Если телефон в сети с входом через браузер (гостиница, кафе) — сначала войдите в неё."
        const val TIMEOUT = "Сервер не отвечает: нет интернета, сервер выключен или порт 443 закрыт."
        const val RATE_LIMITED = "Сервер временно ограничил запросы (429) — телефон повторит позже."

        fun classify(e: IOException): ServerLocated.NotFound = when (e) {
            is UnknownHostException -> ServerLocated.NotFound("dns", DNS)
            is SSLException -> ServerLocated.NotFound("tls", TLS)
            is PcHttpException -> if (e.status == 429) ServerLocated.NotFound("rate_limited", RATE_LIMITED, 429)
            else ServerLocated.NotFound("http", httpReason(e.status), e.status)
            is InterruptedIOException, is java.net.ConnectException, is java.net.NoRouteToHostException ->
                ServerLocated.NotFound("timeout", TIMEOUT)
            else -> ServerLocated.NotFound("network", "Нет связи с сервером (${e.javaClass.simpleName}).")
        }

        fun httpReason(status: Int): String = when {
            status in 500..599 -> "Сервер ответил $status: прокси работает, но приёмник HealthBridge за ним не запущен или упал."
            status == 404 -> "Сервер ответил 404: по этому адресу нет приёмника HealthBridge (проверьте адрес и маршрут /v1/* в прокси)."
            else -> "Сервер ответил $status — это не приёмник HealthBridge или прокси настроен иначе."
        }
    }
}

/**
 * Смена подключения (docs/PROTOCOL.md «Выбор подключения на телефоне»): очередь пакетов очищается, отметки чтения
 * всех типов сбрасываются — новое место получит данные за период первичной загрузки и сверку. Сопряжения не стираются.
 */
object ConnectionSwitch {
    /** Нужно ли предупредить: есть что терять (сопряжённое активное подключение или пакеты в очереди). */
    fun needsWarning(store: SyncStore, outbox: Outbox, to: ConnMode): Boolean =
        store.mode != to && (store.endpoint != null || outbox.size > 0)

    fun apply(store: SyncStore, outbox: Outbox, to: ConnMode) {
        outbox.clear()
        store.resetSyncState()
        store.clearFailures()
        store.lastOkAt = null
        store.mode = to
    }
}
