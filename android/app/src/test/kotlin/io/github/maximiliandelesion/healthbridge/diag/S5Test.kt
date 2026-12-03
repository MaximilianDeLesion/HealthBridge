package io.github.maximiliandelesion.healthbridge.diag

import io.github.maximiliandelesion.healthbridge.sync.Collected
import io.github.maximiliandelesion.healthbridge.sync.OutBatch
import io.github.maximiliandelesion.healthbridge.sync.OutRecord
import io.github.maximiliandelesion.healthbridge.sync.Outbox
import io.github.maximiliandelesion.healthbridge.sync.RetryPolicy
import io.github.maximiliandelesion.healthbridge.sync.SyncEngine
import io.github.maximiliandelesion.healthbridge.sync.TokenCipher
import io.github.maximiliandelesion.healthbridge.sync.TokenMigration
import io.github.maximiliandelesion.healthbridge.work.BgLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class S5Test {
    // --- A-16: нарастающая пауза ---------------------------------------------------------------------
    @Test
    fun retryPauseGrowsUpToAnHour() {
        assertEquals(Duration.ZERO, RetryPolicy.pauseAfter(0))
        assertEquals(listOf(15L, 30L, 60L, 60L, 60L), (1..5).map { RetryPolicy.pauseAfter(it).toMinutes() })
        assertEquals(60L, RetryPolicy.pauseAfter(1000).toMinutes())
    }

    @Test
    fun scheduledAttemptWaitsForThePause() {
        val t = Instant.parse("2026-12-03T10:00:00Z")
        assertTrue(RetryPolicy.due(0, null, t))
        assertFalse(RetryPolicy.due(2, t, t.plus(Duration.ofMinutes(20))))
        assertTrue(RetryPolicy.due(2, t, t.plus(Duration.ofMinutes(29)))) // запас 1 мин: WorkManager запускает не точно
        assertEquals(t.plus(Duration.ofMinutes(60)), RetryPolicy.nextAt(7, t))
    }

    // --- шифрование токена: перенос открытого токена -------------------------------------------------
    private object Rot : TokenCipher {
        override fun encrypt(plain: String) = "enc:" + plain.reversed()
        override fun decrypt(enc: String): String {
            require(enc.startsWith("enc:"))
            return enc.removePrefix("enc:").reversed()
        }
    }

    private object NoKeystore : TokenCipher {
        override fun encrypt(plain: String): String = throw IllegalStateException("no keystore")
        override fun decrypt(enc: String): String = throw IllegalStateException("no keystore")
    }

    @Test
    fun plainTokenOfOldVersionIsEncrypted() {
        val r = TokenMigration.resolve("secret-token", null, Rot)
        assertEquals(TokenMigration.Outcome.Ok("secret-token", reEncrypted = "enc:nekot-terces"), r)
        assertEquals(TokenMigration.Outcome.Ok("secret-token"), TokenMigration.resolve(null, "enc:nekot-terces", Rot))
        assertEquals(TokenMigration.Outcome.Missing, TokenMigration.resolve(null, null, Rot))
    }

    @Test
    fun brokenEncryptedTokenAsksToPairAgain() {
        assertTrue(TokenMigration.resolve(null, "garbage", Rot) is TokenMigration.Outcome.Broken)
        // сбой между записями: открытый остался — берём его и шифруем заново
        assertEquals(TokenMigration.Outcome.Ok("t", reEncrypted = "enc:t"), TokenMigration.resolve("t", "garbage", Rot))
        // Keystore недоступен — сопряжение не теряется
        assertEquals(TokenMigration.Outcome.Ok("t"), TokenMigration.resolve("t", null, NoKeystore))
    }

    // --- D-2: журнал с уровнем и шагом ---------------------------------------------------------------
    @Test
    fun logLinesCarryLevelAndStep() {
        val dir = Files.createTempDirectory("bglog").toFile()
        val log = BgLog(java.io.File(dir, "bglog.txt"))
        log.add("служба", "Wi-Fi подключён")
        log.add("цепочка", "Поиск ПК: ПК не найден", BgLog.Level.E, 5)
        log.add("цепочка", "шаг 10", BgLog.Level.W, 10)
        val lines = log.lines()
        assertEquals(listOf(null, 5, 10), lines.map { it.step })
        assertEquals(listOf(BgLog.Level.I, BgLog.Level.E, BgLog.Level.W), lines.map { it.level })
        assertEquals("служба", lines[0].source)
        assertEquals("Поиск ПК: ПК не найден", lines[1].text)
        // строка 0.4.x без уровня читается
        val old = BgLog.parse("03.12 01:59:00 · служба · Wi-Fi: ошибка IOException")
        assertEquals(BgLog.Level.E, old.level)
        assertNull(old.step)
        assertEquals("служба", old.source)
    }

    // --- 10 шагов и плашка D-1 -----------------------------------------------------------------------
    private val now = Instant.parse("2026-12-03T12:00:00Z").toEpochMilli()
    private val env = EnvSnapshot(now, wifi = true, phoneIp = "192.168.1.30", shealthVersion = "6.30", sdkGranted = 15,
        hcGranted = 10, hcTotal = 12)
    private val hello = HelloTrace(1, "0.4.0", "DESKTOP", true, listOf("deleted", "present", "dry_run"))

    private fun okTrace() = SyncTrace("sync", now - 60_000, finishedMs = now - 50_000,
        locate = LocateTrace(true, "192.168.1.20", 8765, "last", ms = 120),
        hello = hello,
        read = ReadTrace(listOf(TypeRead("sdk.EXERCISE", "Тренировки", 2, 0), TypeRead("sdk.HEART_RATE", "Пульс", 0, 900)), 800),
        build = BuildTrace(batches = 2, records = 2, points = 900, rawBytes = 80_000, gzBytes = 9_000),
        send = SendTrace(sent = 2, lastHttp = 200, maxAttempt = 1, attempts = 3, ms = 300),
        confirm = ConfirmTrace(accepted = 902),
        status = StatusTrace(ok = true, version = "0.4.0", dbOk = true, dbRecords = 100, mcpInstalled = true,
            mcpLastCallAt = "2026-12-03T11:00:00+03:00"),
    )

    @Test
    fun allStepsOk() {
        val steps = ChainBuilder.build(env, okTrace())
        assertEquals((1..10).toList(), steps.map { it.n })
        assertEquals(List(10) { StepStatus.OK }, steps.map { it.status })
        val b = ChainBuilder.banner(steps, env, okTrace())
        assertEquals(StepStatus.OK, b.status)
        assertTrue(b.title.startsWith("Все шаги успешны"))
    }

    @Test
    fun switchedOffPcIsAClearErrorAndDataWaits() {
        val e = env.copy(queueBatches = 3, queueBytes = 50_000, failCount = 4, failSinceMs = now - 3 * 3600_000L,
            nextRetryMs = now + 30 * 60_000L)
        val t = SyncTrace("sync", now - 1000, finishedMs = now,
            locate = LocateTrace(false, "192.168.1.20", 8765, mdnsSeen = 0, reason = "не найден"))
        val steps = ChainBuilder.build(e, t)
        val s5 = steps[4]
        assertEquals(StepStatus.ERROR, s5.status)
        assertTrue(s5.problem!!.contains("ПК не найден"))
        assertTrue(s5.problem!!.contains("неудачных попыток подряд: 4"))
        assertTrue(s5.hint!!.contains("Данные не теряются"))
        assertEquals(StepAction.CHECK_PC, s5.action)
        assertEquals(StepStatus.SKIPPED, steps[5].status)
        assertTrue(steps[7].detail.contains("в очереди на телефоне пакетов 3"))
        val b = ChainBuilder.banner(steps, e, t)
        assertEquals(StepStatus.ERROR, b.status)
        assertEquals(5, b.step)
        // журнал получает ошибку шага 5
        assertTrue(ChainBuilder.logLines(t, e).any { it.first == 'E' && it.second == 5 })
    }

    @Test
    fun mdnsSeesPcButItDoesNotAnswer() {
        val t = SyncTrace("check", now, locate = LocateTrace(false, "192.168.1.20", 8765, mdnsSeen = 1))
        val s5 = ChainBuilder.build(env, t)[4]
        assertEquals(StepStatus.ERROR, s5.status)
        assertTrue(s5.hint!!.contains("брандмауэр"))
    }

    @Test
    fun pinMismatchAndRevokedPhone() {
        val pin = ChainBuilder.build(env, SyncTrace("check", now, locate = LocateTrace(false, "h", 1, pinMismatch = true)))
        assertEquals(StepStatus.WARN, pin[4].status)
        assertEquals(StepStatus.ERROR, pin[5].status)
        assertEquals(StepAction.PAIR, pin[5].action)
        val revoked = ChainBuilder.build(env, SyncTrace("check", now, locate = LocateTrace(true, "h", 1, "last"), hello = hello.copy(paired = false)))
        assertEquals(StepStatus.ERROR, revoked[5].status)
        assertTrue(revoked[5].problem!!.contains("не узнаёт"))
    }

    @Test
    fun outdatedReceiverAsksForRestart() {
        val t = okTrace().copy(hello = hello.copy(version = "0.3.1", features = listOf("deleted", "present")),
            status = StatusTrace(ok = true, dbRecords = 5))
        val steps = ChainBuilder.build(env, t)
        assertEquals(StepStatus.WARN, steps[5].status)
        assertTrue(steps[5].hint!!.contains("install-autostart"))
        assertEquals(StepStatus.WARN, steps[9].status)
    }

    @Test
    fun mcpNotInstalledOrNeverCalled() {
        val no = okTrace().copy(status = okTrace().status!!.copy(mcpInstalled = false))
        val s10 = ChainBuilder.build(env, no)[9]
        assertEquals(StepStatus.ERROR, s10.status)
        assertTrue(s10.hint!!.contains("install-claude"))
        val never = okTrace().copy(status = okTrace().status!!.copy(mcpLastCallAt = null))
        assertEquals(StepStatus.WARN, ChainBuilder.build(env, never)[9].status)
        val db = okTrace().copy(status = okTrace().status!!.copy(dbOk = false, dbError = "DatabaseError"))
        assertEquals(StepStatus.ERROR, ChainBuilder.build(env, db)[9].status)
    }

    @Test
    fun queueLimitWarnsThenStops() {
        val near = ChainBuilder.build(env.copy(queueBatches = 900, queueBytes = 170L * 1024 * 1024), okTrace())[6]
        assertEquals(StepStatus.WARN, near.status)
        val full = ChainBuilder.build(env.copy(queueBatches = 1000, queueBytes = 201L * 1024 * 1024), okTrace())[6]
        assertEquals(StepStatus.ERROR, full.status)
        assertTrue(full.hint!!.contains("не потеряны"))
        assertEquals(Outbox.MAX_BYTES, ChainBuilder.MAX_QUEUE_BYTES)
        assertEquals(Outbox.WARN_BYTES, ChainBuilder.WARN_QUEUE_BYTES)
    }

    @Test
    fun rejectedRecordsAreShownWithTheFirstError() {
        val t = okTrace().copy(confirm = ConfirmTrace(accepted = 3, rejected = 1,
            errors = mutableListOf(ErrorItem("samsung_sdk/steps/x", "schema", "end before start"))))
        val s9 = ChainBuilder.build(env, t)[8]
        assertEquals(StepStatus.WARN, s9.status)
        assertTrue(s9.problem!!.contains("samsung_sdk/steps/x"))
    }

    @Test
    fun dryRunGoesThroughTheWholeChain() {
        val t = okTrace().copy(kind = "dry_run", send = SendTrace(dryChecked = 2, lastHttp = 200, ms = 100),
            confirm = ConfirmTrace(accepted = 2, duplicates = 900))
        val steps = ChainBuilder.build(env, t)
        assertEquals(List(10) { StepStatus.OK }, steps.map { it.status })
        assertTrue(steps[7].detail.contains("ничего не сохранил"))
        assertTrue(steps[8].detail.startsWith("было бы:"))
        val old = ChainBuilder.build(env, t.copy(send = SendTrace(dryUnsupported = true)))
        assertEquals(StepStatus.WARN, old[7].status)
    }

    @Test
    fun phoneSideProblems() {
        val mobile = ChainBuilder.build(env.copy(wifi = false, cellular = true), null)
        assertEquals(StepStatus.ERROR, mobile[0].status)
        assertEquals(StepAction.WIFI_SETTINGS, mobile[0].action)
        val noSdkPerm = ChainBuilder.build(env.copy(sdkGranted = 0), null)
        assertEquals(StepAction.SDK_PERMISSIONS, noSdkPerm[1].action)
        val sdkDown = ChainBuilder.build(env.copy(sdkError = "HealthDataException"), null)
        assertEquals(StepStatus.ERROR, sdkDown[2].status)
        assertTrue(sdkDown[2].hint!!.contains("режим разработчика"))
        val unpaired = ChainBuilder.build(env.copy(paired = false), null)
        assertEquals(StepAction.PAIR, unpaired[4].action)
        assertEquals(StepStatus.WAITING, unpaired[3].status)
        val b = ChainBuilder.banner(ChainBuilder.build(env, null), env, null)
        assertEquals(StepStatus.WAITING, b.status)
    }

    @Test
    fun busyMarksRunningAndWaiting() {
        val steps = ChainBuilder.build(env, okTrace(), busyStep = 5)
        assertEquals(StepStatus.RUNNING, steps[4].status)
        assertTrue(steps.drop(5).all { it.status == StepStatus.WAITING })
        assertEquals(StepStatus.OK, steps[3].status)
    }

    @Test
    fun reportHasNoPacketContent() {
        val text = DebugReport.text("0.5.0", "Samsung SM-F", env, ChainBuilder.build(env, okTrace()),
            ChainBuilder.banner(ChainBuilder.build(env, okTrace()), env, okTrace()), listOf(okTrace()), listOf("03.12 · I · x · y"),
            tokenEncrypted = true, sendAttempts = 3)
        assertTrue(text.contains("10. MCP на ПК — успех"))
        assertTrue(text.contains("зашифрован"))
        assertFalse(text.contains("\"values\""))
    }

    // --- A-17: очередь переживает перезапуск -------------------------------------------------------
    @Test
    fun outboxSurvivesRestartInOrderAndReportsSizes() {
        val dir = Files.createTempDirectory("outbox").toFile()
        val c = Collected()
        repeat(3) { c.records += OutRecord("samsung_sdk", "steps", "daily:2026-12-0${it + 1}", "2026-12-0${it + 1}T00:00:00+03:00") }
        val bs = SyncEngine.batches(c, "dev")
        val sizes = Outbox(dir).enqueue("sdk.STEPS", bs)
        assertEquals(1, sizes.size)
        assertTrue(sizes[0].first > sizes[0].second || sizes[0].first < 400) // маленький JSON gzip может не сжать
        Outbox(dir).enqueue("sdk.EXERCISE", listOf(OutBatch("b2", "dev", "2026-12-03T10:00:00+03:00")))
        val again = Outbox(dir) // «перезапуск приложения»
        assertEquals(listOf("sdk.STEPS", "sdk.EXERCISE"), again.entries().map { it.key })
        assertEquals(bs[0].batchId, again.read(again.entries()[0]).batchId) // тот же batch_id при повторе
        again.remove(again.entries()[0])
        assertEquals(listOf("sdk.EXERCISE"), Outbox(dir).entries().map { it.key })
    }
}
