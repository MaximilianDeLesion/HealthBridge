package io.github.maximiliandelesion.healthbridge.watch

import android.app.NotificationManager
import android.content.Context
import org.robolectric.RuntimeEnvironment
import io.github.maximiliandelesion.healthbridge.work.BgLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.3.2: сценарий бага без перезапуска процесса. Процесс жив (те же объекты, хранилище и менеджер уведомлений),
 * приходит заряд ниже порога — уведомление должно быть в шторке. И: отметка «уже предупредили» осталась, а
 * уведомление пропало не по воле пользователя — следующий заряд или открытие приложения показывают его снова.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchAlertFlowTest {
    private val ctx: Context = RuntimeEnvironment.getApplication()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private var t = 1_000_000L

    private fun reading(level: Int, charging: Boolean = false): WatchReading {
        t += 15 * 60_000
        return WatchReading(level, charging, t, t + 1_000, "change")
    }

    private fun shown(): Boolean = nm.activeNotifications.any { it.id == 28 }

    @Before fun clean() {
        ctx.getSharedPreferences("watch_battery", Context.MODE_PRIVATE).edit().clear().commit()
        nm.cancelAll()
        BgLog.of(ctx).clear()
    }

    @Test fun liveProcessReadingBelowThresholdShowsNotification() {
        WatchBattery.onReading(ctx, reading(40))
        assertFalse(shown())
        WatchBattery.onReading(ctx, reading(19))
        assertTrue(shown())
        assertEquals(19, WatchStore(ctx).alertedAt)
        val log = BgLog.of(ctx).read().joinToString("\n")
        assertTrue(log, log.contains("уведомление показано"))
        assertTrue(log, log.contains("уведомление не нужно"))
    }

    @Test fun lostNotificationComesBackOnNextReadingAndOnRecheck() {
        WatchBattery.onReading(ctx, reading(19))
        assertTrue(shown())
        // Уведомление убрала система (удалён канал при обновлении, остановка приложения), отметка осталась.
        nm.cancelAll()
        assertEquals(19, WatchStore(ctx).alertedAt)
        WatchBattery.onReading(ctx, reading(17))
        assertTrue("новый заряд показывает пропавшее уведомление", shown())
        nm.cancelAll()
        WatchBattery.recheck(ctx, "открытие приложения")
        assertTrue("открытие приложения показывает пропавшее уведомление", shown())
    }

    @Test fun sameReadingAgainStillRechecks() {
        val r = reading(18)
        WatchBattery.onReading(ctx, r)
        nm.cancelAll()
        WatchBattery.onReading(ctx, r) // тот же заряд из Data Layer при открытии приложения
        assertTrue(shown())
    }

    @Test fun userDismissKeepsItHiddenUntilFurtherDrop() {
        WatchBattery.onReading(ctx, reading(19))
        nm.cancelAll()
        WatchBattery.onDismissed(ctx) // так приходит setDeleteIntent, когда смахнул пользователь
        WatchBattery.onReading(ctx, reading(16))
        assertFalse(shown())
        WatchBattery.onReading(ctx, reading(9))
        assertTrue(shown())
    }

    @Test fun pinnedDismissIsShownAgain() {
        WatchBattery.setSettings(ctx, WatchAlertSettings(pinned = true))
        WatchBattery.onReading(ctx, reading(19))
        nm.cancelAll()
        WatchBattery.onDismissed(ctx)
        assertTrue(shown())
    }

    @Test fun thresholdChangeShowsAtOnceAndChargingRemoves() {
        WatchBattery.onReading(ctx, reading(63))
        assertFalse(shown())
        WatchBattery.setSettings(ctx, WatchAlertSettings(threshold = 64))
        assertTrue(shown())
        WatchBattery.onReading(ctx, reading(63, charging = true))
        assertFalse(shown())
        assertNull(WatchStore(ctx).alertedAt)
    }
}
