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
            val link = store.endpoint
            trace.mode = store.mode.key
            var reachable = false
            if (link == null) {
                if (!dryRun) {
                    trace.error = notPaired(store)
                    return SyncReport(dryRun, startedAt, "—", emptyList(), trace.error)
                }
            } else {
                onProgress(SyncProgress(0, 0, if (link.isServer) STEP_SERVER else STEP_LOCATE))
                when (val r = locate(app, store, link, trace)) {
                    LocateResult.NOT_FOUND, LocateResult.PIN -> if (!dryRun) {
                        store.recordFailure()
                        return SyncReport(dryRun, startedAt, "—", emptyList(), pending = outbox.size,
                            stopped = trace.locate?.reason, retryLater = r == LocateResult.NOT_FOUND)
                    }
                    // Токен не действует (отозван): отправка всё равно получит 401 — не читаем зря.
                    LocateResult.UNPAIRED -> if (!dryRun) return SyncReport(dryRun, startedAt, "—", emptyList(), pending = outbox.size,
                        stopped = SyncEngine.stopUnauthorized(link.isServer))
                    LocateResult.OK -> reachable = true
                }
            }
            val hc = if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(app) else null
            val preview = if (dryRun) ArrayList<String>() else null
            val report = SyncEngine(store, SamsungSdkSource.create(app), hc, outbox, trace, preview,
                io.github.maximiliandelesion.healthbridge.watch.WatchStore(app))
                .run(dryRun, forceReconcile, onProgress, pcReachable = reachable)
            if (preview != null) DiagStore.lastPreview = preview
            val current = store.endpoint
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
            // Уведомление службы показывает итог любой синхронизации, а не только своей (с экрана, по расписанию).
            if (!dryRun) io.github.maximiliandelesion.healthbridge.work.SyncService.refresh()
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
            val link = store.endpoint
            trace.mode = store.mode.key
            if (link == null) {
                trace.error = notPaired(store)
                return trace
            }
            if (locate(app, store, link, trace) == LocateResult.OK) {
                trace.status = status(link)
                store.clearFailures()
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

    private enum class LocateResult { OK, UNPAIRED, NOT_FOUND, PIN }

    /**
     * Шаги 5–6: ПК — по последнему адресу и mDNS с проверкой отпечатка; сервер — `GET /v1/hello` по адресу из QR,
     * сертификат проверяет система. Пишет [SyncTrace.locate] и [SyncTrace.hello].
     */
    private suspend fun locate(app: Context, store: SyncStore, link: Endpoint, trace: SyncTrace): LocateResult {
        val t0 = System.currentTimeMillis()
        val hello: HelloResponse
        when (link) {
            is Endpoint.Pc -> when (val l = PcLocator(NsdFinder(app)).locate(link.link)) {
                is Located.NotFound -> {
                    trace.locate = LocateTrace(false, link.link.host, link.link.port, null, l.mdnsSeen, l.pinMismatch, l.reason,
                        System.currentTimeMillis() - t0)
                    return if (l.pinMismatch) LocateResult.PIN else LocateResult.NOT_FOUND
                }
                is Located.Found -> {
                    if (l.moved) store.pc = l.link
                    trace.locate = LocateTrace(true, l.link.host, l.link.port, if (l.moved) "mdns" else "last", ms = System.currentTimeMillis() - t0)
                    hello = l.hello
                }
            }
            is Endpoint.Server -> when (val l = ServerLocator().locate(link.link)) {
                is ServerLocated.NotFound -> {
                    trace.locate = LocateTrace(false, link.link.url, null, "server", reason = l.reason, ms = System.currentTimeMillis() - t0,
                        kind = l.kind, http = l.http)
                    return LocateResult.NOT_FOUND
                }
                is ServerLocated.Found -> {
                    trace.locate = LocateTrace(true, link.link.url, null, "server", ms = System.currentTimeMillis() - t0)
                    hello = l.hello
                }
            }
        }
        trace.hello = HelloTrace(hello.proto, hello.version, hello.name, hello.paired, hello.features, hello.mode)
        return if (hello.paired) LocateResult.OK else LocateResult.UNPAIRED
    }

    private fun notPaired(store: SyncStore): String = when {
        store.tokenBroken -> if (store.mode == ConnMode.SERVER) TOKEN_BROKEN_SERVER else TOKEN_BROKEN
        store.mode == ConnMode.SERVER -> NOT_PAIRED_SERVER
        else -> NOT_PAIRED
    }

    private fun status(link: Endpoint): StatusTrace = try {
        val client = link.client()
        val s = client.status()
        StatusTrace(
            ok = true, version = s.version, dbOk = s.db?.ok, dbError = s.db?.error, dbRecords = s.dbRecords,
            totalCounts = s.counts.values.sum(), types = s.counts.size, lastReceiveAt = s.lastReceiveAt,
            mcpInstalled = s.mcp?.installed, mcpLastCallAt = s.mcp?.lastCallAt ?: s.lastMcpCallAt,
            lastBatchAt = s.lastBatch?.at, problems24h = s.problems24h,
            lastProblem = s.lastProblem?.let { "${it.step}/${it.code}" + (it.message?.let { m -> ": ${m.take(120)}" } ?: "") },
            mcpProbe = if (link.isServer) PcClient.forServer((link as Endpoint.Server).link.url).probeMcp() else null,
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
                "check" -> if (trace.mode == ConnMode.SERVER.key) "проверка сервера" else "проверка ПК"
                else -> "цепочка"
            }
            trace.error?.let { log.add(who, it, BgLog.Level.E, if (it in setOf(NOT_PAIRED, TOKEN_BROKEN, NOT_PAIRED_SERVER, TOKEN_BROKEN_SERVER)) 5 else null) }
            for ((lv, step, text) in ChainBuilder.logLines(trace, EnvProbe.light(app))) {
                log.add(who, text, BgLog.Level.entries.first { it.mark == lv }, step)
            }
        }
    }

    const val STEP_LOCATE = "Поиск ПК"
    const val NOT_PAIRED = "ПК не сопряжён"
    const val TOKEN_BROKEN = "Токен ПК на телефоне не расшифровывается — сопрягите заново"
    const val STEP_SERVER = "Связь с сервером"
    const val NOT_PAIRED_SERVER = "Сервер не сопряжён"
    const val TOKEN_BROKEN_SERVER = "Токен сервера на телефоне не расшифровывается — сопрягите заново"
}
