package io.github.maximiliandelesion.healthbridge.sync

import android.util.Log
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** Служба HealthBridge, найденная по mDNS: адрес, порт и TXT. */
data class FoundService(val host: String, val port: Int, val txt: Map<String, String>)

/** Поиск служб `_healthbridge._tcp` в локальной сети (на телефоне — [NsdFinder]). */
fun interface ServiceFinder {
    suspend fun find(timeoutMs: Long, accept: (FoundService) -> Boolean): List<FoundService>
}

sealed class Located {
    /** ПК ответил с правильным отпечатком. [moved] — адрес найден заново по mDNS и сохранён. */
    data class Found(val link: PcLink, val hello: HelloResponse, val moved: Boolean) : Located()

    data class NotFound(val reason: String) : Located()
}

/**
 * Поиск сопряжённого ПК (ТЗ A-13, A-15; docs/PROTOCOL.md «Поиск ПК (mDNS)»): сначала последний известный
 * адрес, потом mDNS — службы с `fp`, равным началу запомненного отпечатка. Доверие — только полный отпечаток
 * при TLS-соединении (PcClient), адресу из mDNS не доверяем.
 */
class PcLocator(
    private val finder: ServiceFinder?,
    private val hello: (host: String, port: Int, link: PcLink) -> HelloResponse = { h, p, l -> PcClient(h, p, l.fp, l.token).hello() },
) {
    suspend fun locate(link: PcLink): Located {
        val direct = tryHello(link.host, link.port, link)
        if (direct != null) return Located.Found(link, direct, moved = false)
        if (finder == null) return Located.NotFound(NOT_FOUND)
        val found = try {
            finder.find(MDNS_TIMEOUT_MS) { matches(it.txt, link.fp) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "mDNS search failed: ${e.javaClass.simpleName}")
            emptyList()
        }
        for (s in found) {
            if (s.host == link.host && s.port == link.port) continue
            val h = tryHello(s.host, s.port, link) ?: continue
            Log.i(TAG, "PC found by mDNS at a new address")
            return Located.Found(link.copy(host = s.host, port = s.port), h, moved = true)
        }
        return Located.NotFound(if (found.isEmpty()) NOT_FOUND else NOT_ANSWERING)
    }

    private fun tryHello(host: String, port: Int, link: PcLink): HelloResponse? = try {
        hello(host, port, link)
    } catch (e: IOException) { // нет соединения, тайм-аут, чужой отпечаток (PinMismatchException), ошибка HTTP
        Log.i(TAG, "hello failed: ${e.javaClass.simpleName}")
        null
    }

    companion object {
        private const val TAG = "HealthBridgeLocate"
        const val MDNS_TIMEOUT_MS = 10_000L
        const val FP_PREFIX_LEN = 16
        const val NOT_FOUND = "ПК не найден ни по последнему адресу, ни по mDNS: он выключен, приёмник не запущен или телефон в другой сети."
        const val NOT_ANSWERING = "ПК найден по mDNS, но не отвечает: проверьте брандмауэр Windows (частная сеть, порт 8765)."

        /** TXT подходит: протокол 1 и `fp` — начало запомненного отпечатка. */
        fun matches(txt: Map<String, String>, pinnedFp: String): Boolean {
            val fp = txt["fp"]?.lowercase() ?: return false
            return txt["proto"] == "1" && fp.length >= FP_PREFIX_LEN && pinnedFp.lowercase().startsWith(fp)
        }
    }
}
