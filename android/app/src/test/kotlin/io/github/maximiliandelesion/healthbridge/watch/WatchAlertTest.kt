package io.github.maximiliandelesion.healthbridge.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S8: когда телефон предупреждает о заряде часов. */
class WatchAlertTest {
    private val on = WatchAlertSettings(enabled = true, threshold = 20, repeat = true)
    private val once = on.copy(repeat = false)

    /** Прогон по ряду зарядов: на каких уровнях появилось уведомление. */
    private fun run(levels: List<Pair<Int, Boolean>>, s: WatchAlertSettings): List<Int> {
        var alerted: Int? = null
        val shown = ArrayList<Int>()
        for ((level, charging) in levels) {
            val d = WatchAlert.decide(level, charging, s, alerted)
            if (d.notify) shown += level
            alerted = d.alertedAt
        }
        return shown
    }

    @Test fun aboveThresholdNoAlert() {
        val d = WatchAlert.decide(20, false, on, null)
        assertFalse(d.notify); assertFalse(d.cancel); assertNull(d.alertedAt)
    }

    @Test fun belowThresholdAlertsOnce() {
        val d = WatchAlert.decide(19, false, on, null)
        assertTrue(d.notify); assertEquals(19, d.alertedAt)
        val again = WatchAlert.decide(15, false, on, 19)
        assertFalse(again.notify); assertEquals(19, again.alertedAt)
    }

    @Test fun repeatEveryTenPercent() = assertEquals(listOf(19, 9), run((25 downTo 1 step 2).map { it to false } + (19 downTo 1 step 5).map { it to false }, on))

    @Test fun repeatOnRealSendPattern() {
        // Часы шлют 25, 20, 19 (порог), 14, 9, 4 — уведомления на 19 и 9.
        assertEquals(listOf(19, 9), run(listOf(25, 20, 19, 14, 9, 4).map { it to false }, on))
    }

    @Test fun onceUntilChargingWithoutRepeat() =
        assertEquals(listOf(19), run(listOf(25, 19, 14, 9, 4).map { it to false }, once))

    @Test fun chargingResetsAndCancels() {
        val d = WatchAlert.decide(12, true, on, 14)
        assertFalse(d.notify); assertTrue(d.cancel); assertNull(d.alertedAt)
        // После зарядки и нового разряда — снова предупреждение.
        assertEquals(listOf(18, 15), run(listOf(18 to false, 18 to true, 90 to false, 30 to false, 15 to false), on))
    }

    @Test fun backAboveThresholdCancels() {
        val d = WatchAlert.decide(25, false, on, 18)
        assertTrue(d.cancel); assertNull(d.alertedAt)
    }

    @Test fun disabledNeverAlertsAndCancelsActive() {
        assertEquals(emptyList<Int>(), run(listOf(10 to false, 5 to false), on.copy(enabled = false)))
        assertTrue(WatchAlert.decide(10, false, on.copy(enabled = false), 10).cancel)
    }

    @Test fun raisingThresholdAboveCurrentAlertsAtOnce() {
        // Проверка из docs/WATCH.md: заряд 63 %, порог поднят до 64 % — уведомление сразу.
        assertTrue(WatchAlert.decide(63, false, on.copy(threshold = 64), null).notify)
        assertFalse(WatchAlert.decide(63, false, on.copy(threshold = 63), null).notify)
    }

    @Test fun parseThreshold() {
        assertEquals(20, WatchAlert.parseThreshold(" 20 "))
        assertEquals(35, WatchAlert.parseThreshold("35 %"))
        assertNull(WatchAlert.parseThreshold("4"))
        assertNull(WatchAlert.parseThreshold("96"))
        assertNull(WatchAlert.parseThreshold("abc"))
    }

    @Test fun pointsRoundTrip() {
        val pts = listOf(WatchPoint(1_000L, 80, 1_500L), WatchPoint(2_000L, 75, 2_100L))
        assertEquals(pts, WatchStore.decode(WatchStore.encode(pts)))
        assertEquals(emptyList<WatchPoint>(), WatchStore.decode(null))
        assertEquals(emptyList<WatchPoint>(), WatchStore.decode(""))
        assertEquals(listOf(WatchPoint(1, 2, 3)), WatchStore.decode("1,2,3;bad;4,x,5"))
    }
}

/** S8: ряд `watch_battery` для ПК (docs/PROTOCOL.md, «Заряд часов»). */
class WatchSeriesTest {
    @Test fun onlyNewPointsGoToSeries() {
        val pts = listOf(WatchPoint(1_000L, 80, 1_500L), WatchPoint(2_000L, 75, 2_100L), WatchPoint(3_000L, 70, 3_100L))
        val c = io.github.maximiliandelesion.healthbridge.sync.Collected()
        io.github.maximiliandelesion.healthbridge.sync.SyncEngine.collectWatch(pts, 2_100L, c)
        val s = c.series().single()
        assertEquals("watch_battery", s.type)
        assertEquals("hb_watch", s.source)
        assertEquals("pct", s.unit)
        assertNull(s.ref)
        assertEquals(1, s.points.size)
        assertEquals("70", s.points[0][1].toString())

        val all = io.github.maximiliandelesion.healthbridge.sync.Collected()
        io.github.maximiliandelesion.healthbridge.sync.SyncEngine.collectWatch(pts, null, all)
        assertEquals(3, all.pointCount)
        val none = io.github.maximiliandelesion.healthbridge.sync.Collected()
        io.github.maximiliandelesion.healthbridge.sync.SyncEngine.collectWatch(pts, 9_999L, none)
        assertTrue(none.isEmpty)
    }
}

/** 1.3.1: закреплённое уведомление и тихий статус службы. */
class WatchPinTest {
    private val pinned = WatchAlertSettings(enabled = true, threshold = 20, repeat = true, pinned = true)
    private fun r(level: Int, charging: Boolean = false) = WatchReading(level, charging, 1_000L, 1_100L)

    @Test fun repostWhileBelowThresholdAndPinned() = assertTrue(WatchAlert.shouldRepost(pinned, 17, r(17)))

    @Test fun noRepostWhenNotPinned() = assertFalse(WatchAlert.shouldRepost(pinned.copy(pinned = false), 17, r(17)))

    @Test fun noRepostWhenCharging() = assertFalse(WatchAlert.shouldRepost(pinned, 17, r(17, charging = true)))

    @Test fun noRepostWhenBackAboveThreshold() {
        assertFalse(WatchAlert.shouldRepost(pinned, 17, r(20)))
        // Порог опустили ниже текущего заряда — предупреждение больше не действует.
        assertFalse(WatchAlert.shouldRepost(pinned.copy(threshold = 15), 17, r(17)))
    }

    @Test fun noRepostWithoutActiveAlertOrReading() {
        assertFalse(WatchAlert.shouldRepost(pinned, null, r(17)))
        assertFalse(WatchAlert.shouldRepost(pinned, 17, null))
        assertFalse(WatchAlert.shouldRepost(pinned.copy(enabled = false), 17, r(17)))
    }

    @Test fun pinnedDoesNotChangeWhenToNotify() {
        // Закрепление влияет только на вид и повтор после смахивания, не на то, когда предупреждать.
        val levels = listOf(25, 19, 14, 9)
        for (s in listOf(pinned, pinned.copy(pinned = false))) {
            var alerted: Int? = null
            val shown = ArrayList<Int>()
            for (l in levels) {
                val d = WatchAlert.decide(l, false, s, alerted)
                if (d.notify) shown += l
                alerted = d.alertedAt
            }
            assertEquals(listOf(19, 9), shown)
        }
    }

    @Test fun watchAlertHasOwnChannelAndGroup() {
        // Предупреждение о заряде — в своём канале и своей группе, не в канале и группе службы.
        val n = io.github.maximiliandelesion.healthbridge.work.HbNotify
        assertTrue(n.CH_WATCH != n.CH_SERVICE)
        assertTrue(n.GROUP_WATCH != n.GROUP_SERVICE)
    }
}

/** 1.3.2: решение учитывает, есть ли уведомление в шторке на самом деле, и что смахнул пользователь. */
class WatchAlertVisibleTest {
    private val on = WatchAlertSettings(enabled = true, threshold = 20, repeat = true)

    @Test fun lostNotificationIsShownAgain() {
        // Отметка «уже предупредили» осталась (17), а уведомления в шторке нет и его не смахивали:
        // канал 1.3.0 удалён при обновлении, приложение остановили, показать не удалось.
        val d = WatchAlert.decide(16, false, on, alertedAt = 17, visible = false, dismissed = false)
        assertTrue(d.notify)
        assertEquals(17, d.alertedAt)
    }

    @Test fun visibleNotificationIsNotDuplicated() {
        val d = WatchAlert.decide(16, false, on, alertedAt = 17, visible = true, dismissed = false)
        assertFalse(d.notify); assertFalse(d.cancel)
    }

    @Test fun dismissedStaysHiddenUntilTenPercentOrCharging() {
        val d = WatchAlert.decide(15, false, on, alertedAt = 17, visible = false, dismissed = true)
        assertFalse(d.notify); assertTrue(d.dismissed)
        val drop = WatchAlert.decide(7, false, on, alertedAt = 17, visible = false, dismissed = true)
        assertTrue(drop.notify); assertFalse(drop.dismissed)
        val charge = WatchAlert.decide(7, true, on, alertedAt = 17, visible = false, dismissed = true)
        assertFalse(charge.notify); assertFalse(charge.dismissed); assertNull(charge.alertedAt)
    }

    @Test fun everyBranchHasReason() {
        val cases = listOf(
            WatchAlert.decide(10, false, on.copy(enabled = false), null),
            WatchAlert.decide(10, true, on, null),
            WatchAlert.decide(30, false, on, null),
            WatchAlert.decide(10, false, on, null),
            WatchAlert.decide(5, false, on, 17),
            WatchAlert.decide(15, false, on, 17, visible = false),
            WatchAlert.decide(15, false, on, 17, visible = false, dismissed = true),
            WatchAlert.decide(15, false, on, 17, visible = true),
        )
        cases.forEach { assertTrue(it.reason.isNotBlank()) }
        assertEquals(cases.size, cases.map { it.reason }.toSet().size)
    }
}
