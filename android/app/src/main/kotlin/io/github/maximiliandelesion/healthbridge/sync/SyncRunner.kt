package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.DiagStore
import io.github.maximiliandelesion.healthbridge.diag.EnvProbe
import io.github.maximiliandelesion.healthbridge.diag.HelloTrace
import io.github.maximiliandelesion.healthbridge.diag.LocateTrace
import io.github.maximiliandelesion.healthbridge.diag.StatusTrace
import io.github.maximiliandelesion.healthbridge.diag.SyncTrace
import io.github.maximiliandelesion.healthbridge.work.BgLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.time.Instant

/**
 * Единая точка запуска синхронизации — для кнопок на экране, службы и фоновой работы (WorkManager).
 * Один прогон за раз (замок); перед отправкой ПК ищется по последнему адресу и по mDNS (A-13, A-15).
 * Каждый прогон оставляет трассу шагов 4–10 (экран отладки) и строки журнала с номерами шагов (D-2).
 */
object SyncRunner {
    private val mutex = Mutex()

    val busy: Boolean get() = mutex.isLocked

    fun outbox(context: Context) = Outbox(File(context.applicationContext.noBackupFilesDir, "outbox"))

    /**
     * [dryRun] — пробный прогон (A-12): ПК ищется и проверяется, данные читаются и собираются в пакеты, ПК проверяет
     * их через POST /v1/dry-run и ничего не сохраняет; очередь и отметки не меняются.
     * [background] = true: если прогон уже идёт (например, с экрана), вернуть null и не ждать.
     */
    suspend fun run(
        context: Context,
        dryRun: Boolean,
        forceReconcile: Boolean = false,
        background: Boolean = false,
        source: String = "",
        onProgress: (SyncProgress) -> Unit = {},
    ): SyncReport? {
        if (background) {
            if (!mutex.tryLock()) return null
        } else {
            mutex.lock()
        }
        val app = context.applicationContext
        val trace = SyncTrace(if (dryRun) "dry_run" else "sync", System.currentTimeMillis(), source = source)
        val store = SyncStore(app)
        try {
            val outbox = outbox(app)
            val startedAt = Instant.now()
            val link = store.pc
            var reachable = false
            if (link == null) {
                if (!dryRun) {
                    trace.error = if (store.tokenBroken) TOKEN_BROKEN else NOT_PAIRED
                    return SyncReport(dryRun, startedAt, "—", emptyList(), trace.error)
                }
            } else {
                onProgress(SyncProgress(0, 0, STEP_LOCATE))
                val t0 = System.currentTimeMillis()
                when (val l = PcLocator(NsdFinder(app)).locate(link)) {
                    is Located.NotFound -> {
                        trace.locate = LocateTrace(false, link.host, link.port, null, l.mdnsSeen, l.pinMismatch, l.reason,
                            System.currentTimeMillis() - t0)
                        if (!dryRun) {
                            store.recordFailure()
                            return SyncReport(dryRun, startedAt, "—", emptyList(), pending = outbox.size,
                                stopped = l.reason, retryLater = !l.pinMismatch)
                        }
                    }
                    is Located.Found -> {
                        if (l.moved) store.pc = l.link
                        trace.locate = LocateTrace(true, l.link.host, l.link.port, if (l.moved) "mdns" else "last",
                            ms = System.currentTimeMillis() - t0)
                        trace.hello = HelloTrace(l.hello.proto, l.hello.version, l.hello.name, l.hello.paired, l.hello.features)
                        if (!l.hello.paired) {
                            // Токен не действует (отозван): отправка всё равно получит 401 — не читаем зря.
                            if (!dryRun) return SyncReport(dryRun, startedAt, "—", emptyList(), pending = outbox.size,
                                stopped = SyncEngine.STOP_UNAUTHORIZED)
                        } else reachable = true
                    }
                }
            }
            val hc = if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(app) else null
            val preview = if (dryRun) ArrayList<String>() else null
            val report = SyncEngine(store, SamsungSdkSource.create(app), hc, outbox, trace, preview)
                .run(dryRun, forceReconcile, onProgress, pcReachable = reachable)
            if (preview != null) DiagStore.lastPreview = preview
            val current = store.pc
            if (reachable && current != null && report.stopped == null) trace.status = status(current)
            if (!dryRun) {
                if (report.retryLater) store.recordFailure() else if (report.stopped == null) store.clearFailures()
                if (report.ok) store.lastOkAt = report.startedAt
            }
            return report
        } catch (e: CancellationException) {
            trace.error = "прервано"
            throw e
        } catch (e: Exception) {
            trace.error = e.javaClass.simpleName
            throw e
        } finally {
            finish(app, trace)
            mutex.unlock()
        }
    }

    /**
     * «Проверить ПК» (D-3): шаги 5, 6 и 10 — поиск, hello с проверкой отпечатка и токена, статус ПК.
     * Ничего не читает и не отправляет.
     */
    suspend fun check(context: Context, source: String = "кнопка"): SyncTrace {
        val app = context.applicationContext
        val store = SyncStore(app)
        val trace = SyncTrace("check", System.currentTimeMillis(), source = source)
        try {
            val link = store.pc
            if (link == null) {
                trace.error = if (store.tokenBroken) TOKEN_BROKEN else NOT_PAIRED
                return trace
            }
            val t0 = System.currentTimeMillis()
            when (val l = PcLocator(NsdFinder(app)).locate(link)) {
                is Located.NotFound -> trace.locate = LocateTrace(false, link.host, link.port, null, l.mdnsSeen, l.pinMismatch,
                    l.reason, System.currentTimeMillis() - t0)
                is Located.Found -> {
                    if (l.moved) store.pc = l.link
                    trace.locate = LocateTrace(true, l.link.host, l.link.port, if (l.moved) "mdns" else "last", ms = System.currentTimeMillis() - t0)
                    trace.hello = HelloTrace(l.hello.proto, l.hello.version, l.hello.name, l.hello.paired, l.hello.features)
                    if (l.hello.paired) {
                        trace.status = status(l.link)
                        store.clearFailures()
                    }
                }
            }
            return trace
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trace.error = e.javaClass.simpleName
            return trace
        } finally {
            finish(app, trace)
        }
    }

    private fun status(link: PcLink): StatusTrace = try {
        val s = PcClient(link.host, link.port, link.fp, link.token).status()
        StatusTrace(
            ok = true, version = s.version, dbOk = s.db?.ok, dbError = s.db?.error, dbRecords = s.dbRecords,
            totalCounts = s.counts.values.sum(), types = s.counts.size, lastReceiveAt = s.lastReceiveAt,
            mcpInstalled = s.mcp?.installed, mcpLastCallAt = s.mcp?.lastCallAt ?: s.lastMcpCallAt,
            lastBatchAt = s.lastBatch?.at, problems24h = s.problems24h,
            lastProblem = s.lastProblem?.let { "${it.step}/${it.code}" + (it.message?.let { m -> ": ${m.take(120)}" } ?: "") },
        )
    } catch (e: PcHttpException) {
        StatusTrace(ok = false, error = "HTTP ${e.status} ${e.code}")
    } catch (e: Exception) {
        StatusTrace(ok = false, error = e.javaClass.simpleName)
    }

    /** Сохранить трассу и записать в журнал замечания по шагам. */
    private fun finish(app: Context, trace: SyncTrace) {
        trace.finishedMs = System.currentTimeMillis()
        runCatching { DiagStore.of(app).save(trace) }
        runCatching {
            val log = BgLog.of(app)
            val who = when (trace.kind) {
                "dry_run" -> "пробный прогон"
                "check" -> "проверка ПК"
                else -> "цепочка"
            }
            trace.error?.let { log.add(who, it, BgLog.Level.E, if (it == NOT_PAIRED || it == TOKEN_BROKEN) 5 else null) }
            for ((lv, step, text) in ChainBuilder.logLines(trace, EnvProbe.light(app))) {
                log.add(who, text, BgLog.Level.entries.first { it.mark == lv }, step)
            }
        }
    }

    const val STEP_LOCATE = "Поиск ПК"
    const val NOT_PAIRED = "ПК не сопряжён"
    const val TOKEN_BROKEN = "Токен ПК на телефоне не расшифровывается — сопрягите заново"
}
