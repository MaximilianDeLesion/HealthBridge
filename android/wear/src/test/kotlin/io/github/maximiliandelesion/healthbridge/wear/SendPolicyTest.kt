package io.github.maximiliandelesion.healthbridge.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** S8: когда часы шлют заряд на телефон. */
class SendPolicyTest {
    private val t0 = 1_000_000_000L
    private fun r(level: Int, charging: Boolean = false, min: Long = 0) = BatteryReading(level, charging, t0 + min * 60_000)

    @Test fun firstReadingIsSent() = assertEquals(SendReason.FIRST, SendPolicy.decide(null, r(80), 20))

    @Test fun manualAlwaysSent() = assertEquals(SendReason.MANUAL, SendPolicy.decide(r(80), r(80, min = 1), 20, force = true))

    @Test fun smallChangeIsNotSent() {
        assertNull(SendPolicy.decide(r(80), r(76, min = 15), 20))
        assertNull(SendPolicy.decide(r(80), r(84, min = 15), 20))
    }

    @Test fun changeOfFivePercentIsSent() {
        assertEquals(SendReason.CHANGE, SendPolicy.decide(r(80), r(75, min = 15), 20))
        assertEquals(SendReason.CHANGE, SendPolicy.decide(r(40), r(47, min = 15), 20))
    }

    @Test fun crossingThresholdDownIsSentEvenIfSmall() {
        // 21 → 19 при пороге 20: изменение 2 %, но заряд стал ниже порога.
        assertEquals(SendReason.THRESHOLD, SendPolicy.decide(r(21), r(19, min = 15), 20))
        // ровно на пороге — ещё не ниже
        assertNull(SendPolicy.decide(r(22), r(20, min = 15), 20))
        assertEquals(SendReason.THRESHOLD, SendPolicy.decide(r(20), r(19, min = 15), 20))
    }

    @Test fun crossingThresholdUpIsSent() = assertEquals(SendReason.THRESHOLD, SendPolicy.decide(r(19), r(21, min = 15), 20))

    @Test fun chargerChangeIsSent() {
        assertEquals(SendReason.CHARGER, SendPolicy.decide(r(30), r(30, charging = true, min = 1), 20))
        assertEquals(SendReason.CHARGER, SendPolicy.decide(r(99, charging = true), r(99, min = 1), 20))
    }

    @Test fun heartbeatAfterTwoHours() {
        assertNull(SendPolicy.decide(r(60), r(60, min = 119), 20))
        assertEquals(SendReason.HEARTBEAT, SendPolicy.decide(r(60), r(60, min = 120), 20))
    }

    @Test fun clockMovedBackIsSent() = assertEquals(SendReason.HEARTBEAT, SendPolicy.decide(r(60, min = 10), r(60), 20))

    @Test fun thresholdFromPhoneIsUsed() {
        // Пользователь поднял порог до 61 % при заряде 60 %: 62 → 60 уже ниже порога.
        assertEquals(SendReason.THRESHOLD, SendPolicy.decide(r(62), r(60, min = 15), 61))
    }

    @Test fun drainSendsEveryFivePercent() {
        // Разряд по 1 % за проверку: отправки на 75, 70, …, порог 20 — на 19 (переход), дальше на 14, 9.
        var last = r(80)
        val sent = ArrayList<Int>()
        for ((i, level) in (79 downTo 5).withIndex()) {
            val now = r(level, min = (i + 1) * 15L)
            if (SendPolicy.decide(last, now, 20) != null) { sent += level; last = now }
        }
        assertEquals(listOf(75, 70, 65, 60, 55, 50, 45, 40, 35, 30, 25, 20, 19, 14, 9), sent)
    }
}
