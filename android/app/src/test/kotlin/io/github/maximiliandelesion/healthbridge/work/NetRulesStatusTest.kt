package io.github.maximiliandelesion.healthbridge.work

import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** Текст уведомления службы: по состоянию сети и последней отправке, с учётом подключения (ПК / сервер). */
class NetRulesStatusTest {
    private val zone = ZoneId.of("Europe/Moscow")
    private val now = Instant.parse("2026-12-05T12:00:00Z") // 15:00 МСК

    @Test
    fun offlineWaitsForTheRightNetwork() {
        assertEquals("Ждёт домашний Wi-Fi", NetRules.statusText(ConnMode.PC, false, now, now, zone))
        assertEquals("Ждёт сеть", NetRules.statusText(ConnMode.SERVER, false, now, now, zone))
    }

    @Test
    fun onlineShowsLastSendAndWhere() {
        val today = Instant.parse("2026-12-05T11:05:00Z") // 14:05 МСК
        assertEquals("Последняя отправка на сервер — 14:05", NetRules.statusText(ConnMode.SERVER, true, today, now, zone))
        assertEquals("Последняя отправка на ПК — 14:05", NetRules.statusText(ConnMode.PC, true, today, now, zone))
        val earlier = Instant.parse("2026-12-03T20:30:00Z") // 23:30 МСК 3 декабря
        assertEquals("Последняя отправка на сервер — 3.12 23:30", NetRules.statusText(ConnMode.SERVER, true, earlier, now, zone))
    }

    @Test
    fun onlineWithoutSendsYet() {
        assertEquals("Сеть есть, отправок на сервер ещё не было", NetRules.statusText(ConnMode.SERVER, true, null, now, zone))
        assertEquals("Wi-Fi есть, отправок на ПК ещё не было", NetRules.statusText(ConnMode.PC, true, null, now, zone))
    }
}
