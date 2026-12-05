package io.github.maximiliandelesion.healthbridge.sync

import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import io.github.maximiliandelesion.healthbridge.diag.BuildTrace
import io.github.maximiliandelesion.healthbridge.diag.ConfirmTrace
import io.github.maximiliandelesion.healthbridge.diag.ErrorItem
import io.github.maximiliandelesion.healthbridge.diag.IntArray3
import io.github.maximiliandelesion.healthbridge.diag.ReadTrace
import io.github.maximiliandelesion.healthbridge.diag.SendTrace
import io.github.maximiliandelesion.healthbridge.diag.SyncTrace
import io.github.maximiliandelesion.healthbridge.diag.TypeRead
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Итог синхронизации одного типа. Только счётчики — без значений здоровья. */
data class TypeOutcome(
    val key: String,
    val title: String,
    val full: Boolean,
    val records: Int = 0,
    val points: Int = 0,
    val accepted: Int = 0,
    val duplicates: Int = 0,
    val rejected: Int = 0,
    val skippedSamsung: Int = 0,
    val unreadable: Int = 0,
    /** Удалений из источника, отправленных на ПК. */
    val deletions: Int = 0,
    /** Записей, которые ПК пометил удалёнными (по удалениям и сверке). */
    val deletedOnPc: Int = 0,
    /** Отправлена сверка (`present`); null — не делалась, false — пропущена (чтение неполное). */
    val reconciled: Boolean? = null,
    /** Приёмник на ПК не принимает удаления/сверку: отметка типа не сдвинута, удаления уйдут в следующий раз. */
    val receiverOutdated: Boolean = false,
    /** Пакетов этого типа осталось в очереди (ПК стал недоступен). */
    val queued: Int = 0,
    /** Пакетов, которые ПК отклонил насовсем (413/415/422): удалены из очереди. */
    val dropped: Int = 0,
    val droppedReason: String? = null,
    val error: String? = null,
)

data class SyncProgress(val done: Int, val total: Int, val title: String?)

data class SyncReport(
    val dryRun: Boolean,
    val startedAt: Instant,
    val sdkStatus: String,
    val outcomes: List<TypeOutcome>,
    val error: String? = null,
    /** Пакетов в очереди после прогона (A-17). */
    val pending: Int = 0,
    /** Пакетов из очереди прошлых попыток, отправленных в этот раз. */
    val fromQueue: Int = 0,
    /** Отправка остановилась: ПК недоступен, телефон отозван… Новые данные после этого не читались. */
    val stopped: String? = null,
    /** Остановка из-за сети: стоит повторить попытку позже. */
    val retryLater: Boolean = false,
) {
    val ok: Boolean get() = error == null && stopped == null && outcomes.none { it.error != null || it.dropped > 0 } && !receiverOutdated

    val receiverOutdated: Boolean get() = outcomes.any { it.receiverOutdated }

    fun summaryText(): String = buildString {
        append(if (dryRun) "Пробный прогон (ничего не отправлено)" else "Синхронизация")
        append(", ").append(startedAt.atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString().replace('T', ' '))
        append('\n').append("Samsung SDK: ").append(sdkStatus)
        error?.let { append('\n').append("Ошибка: ").append(it) }
        stopped?.let { append('\n').append(it) }
        if (fromQueue > 0) append('\n').append("Из очереди отправлено пакетов: ").append(fromQueue)
        if (pending > 0) append('\n').append("В очереди на телефоне пакетов: ").append(pending)
        if (receiverOutdated) append('\n').append(SyncEngine.OUTDATED_TEXT)
        for (o in outcomes) {
            if (o.records == 0 && o.points == 0 && o.error == null && o.skippedSamsung == 0 && o.unreadable == 0 &&
                o.deletions == 0 && o.deletedOnPc == 0 && o.reconciled != false && o.queued == 0 && o.dropped == 0) continue
            append('\n').append("• ").append(o.title).append(": ")
            val parts = buildList {
                if (o.records > 0) add("записей ${o.records}")
                if (o.points > 0) add("точек ${o.points}")
                if (!dryRun && (o.records > 0 || o.points > 0)) add("принято ${o.accepted}, повторов ${o.duplicates}" + if (o.rejected > 0) ", отклонено ${o.rejected}" else "")
                if (o.skippedSamsung > 0) add("пропущено записей Samsung Health ${o.skippedSamsung} (их отдаёт SDK)")
                if (o.unreadable > 0) add("не прочитано ${o.unreadable}")
                if (o.deletions > 0) add("удалений в источнике ${o.deletions}")
                if (!dryRun && o.deletedOnPc > 0) add("скрыто на ПК ${o.deletedOnPc}")
                if (o.reconciled == true) add("сверка")
                if (o.receiverOutdated) add("удаления и сверка не отправлены: приёмник устарел")
                else if (o.reconciled == false) add("сверка пропущена: чтение неполное")
                if (o.queued > 0) add("в очереди пакетов ${o.queued}")
                if (o.dropped > 0) add("ПК отклонил пакетов ${o.dropped}" + (o.droppedReason?.let { " ($it)" } ?: ""))
                if (o.full) add("полная загрузка")
                o.error?.let { add("ошибка: $it") }
            }
            append(parts.joinToString("; "))
        }
        if (stopped == null && error == null && fromQueue == 0 &&
            outcomes.all { it.records == 0 && it.points == 0 && it.deletions == 0 && it.deletedOnPc == 0 && it.error == null }) {
            append('\n').append("Новых данных нет.")
        }
    }
}

class OutboxFullException : Exception("outbox full")

/**
 * Синхронизация «телефон → ПК» (ТЗ A-6…A-9, A-16, A-17): Samsung Health Data SDK — основной источник,
 * Health Connect — данные других приложений. Прочитанное ложится в очередь [outbox]; отметка типа сдвигается,
 * когда его пакеты записаны в очередь, затем очередь отправляется на ПК по порядку.
 */
class SyncEngine(
    private val store: SyncStore,
    private val sdk: SamsungSdkSource,
    private val hcClient: HealthConnectClient?,
    private val outbox: Outbox,
    /** Шаги 4, 7–9 экрана отладки заполняются сюда (только счётчики и коды). */
    private val trace: SyncTrace = SyncTrace("sync", System.currentTimeMillis()),
    /** Пробный прогон: первые записи пакета для просмотра по явному действию (D-4). Только в памяти. */
    private val preview: MutableList<String>? = null,
    /** S8: история заряда часов (ряд `watch_battery`); null — не отправлять. */
    private val watch: io.github.maximiliandelesion.healthbridge.watch.WatchStore? = null,
) {
    /** Активное подключение — сервер на VPS (тексты остановок «сервер», а не «ПК»). */
    private val server = store.mode == ConnMode.SERVER
    private val build = BuildTrace()
    private val send = SendTrace()
    private val confirm = ConfirmTrace()

    /** Итоги отправки пакетов одного типа (из очереди). */
    private class Sums {
        var accepted = 0
        var duplicates = 0
        var rejected = 0
        var deleted = 0
        var reconcileRefused = false
        var outdated = false
        var dropped = 0
        var dropError: String? = null
    }

    /**
     * [forceReconcile] — сверить удаления по всем типам-записям сейчас (кнопка); иначе сверка типа раз в
     * [RECONCILE_EVERY]. Сверка = полное чтение окна [days] дней и список id (`present`).
     */
    suspend fun run(
        dryRun: Boolean,
        forceReconcile: Boolean = false,
        onProgress: (SyncProgress) -> Unit,
        /** false — ПК не найден (только для пробного прогона): данные читаются и собираются без проверки на ПК. */
        pcReachable: Boolean = true,
    ): SyncReport {
        val startedAt = Instant.now()
        val link = store.endpoint
        if (link == null && !dryRun) return SyncReport(dryRun, startedAt, "—", emptyList(), if (server) "Сервер не сопряжён" else "ПК не сопряжён")
        val client = if (pcReachable) link?.client() else null
        val from = startedAt.minus(Duration.ofDays(store.days.toLong()))

        // Какие типы отдаёт SDK.
        var sdkStatus: String
        val sdkKinds: Set<SdkKind> = if (!sdk.included) {
            sdkStatus = "не включён в эту сборку — данные только из Health Connect"
            emptySet()
        } else try {
            sdk.grantedKinds().also { sdkStatus = if (it.isEmpty()) "нет разрешений (кнопка «Разрешения SDK»)" else "подключён, типов: ${it.size}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sdkStatus = "не подключается (${e.javaClass.simpleName}) — данные только из Health Connect"
            emptySet()
        }

        val hc = hcClient?.let { HcSource(it) }
        val hcGranted: Set<String> = hc?.let { runCatching { it.grantedPermissions() }.getOrDefault(emptySet()) } ?: emptySet()
        val hcSpecs = hc?.let { h -> HcSource.specs.filter { h.permission(it) in hcGranted } }.orEmpty()
        val hcSteps = hc != null && hcGranted.contains(androidx.health.connect.client.permission.HealthPermission.getReadPermission(androidx.health.connect.client.records.StepsRecord::class))

        val sdkOrder = SDK_ORDER.filter { it in sdkKinds }
        var total = sdkOrder.size + hcSpecs.size + (if (hcSteps) 1 else 0)
        var done = 0
        val outcomes = ArrayList<TypeOutcome>()

        fun reconcileDue(key: String): Boolean = forceReconcile ||
            store.lastReconcile(key)?.let { Duration.between(it, startedAt) >= RECONCILE_EVERY } ?: true

        /** Сверка по полному чтению: окно — от начала чтения + запас (сессии точки могут начинаться позже точки). */
        fun present(c: Collected, source: String, type: String, windowFrom: Instant, readStart: Instant, ids: List<String>): Boolean {
            if (ids.size > MAX_PRESENT_IDS) return false
            c.present += PresentItem(source, type, Iso.of(windowFrom.plus(PRESENT_MARGIN)), Iso.of(readStart), ids.distinct())
            return true
        }

        // Что умеет приёмник: без "deleted"/"present" удаления и сверку не отправляем (старый приёмник их молча теряет).
        val features: Set<String>? = if (client == null) null else try {
            client.hello().features.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // не ответил — узнаем по ответу на пакет
        }

        // S8: заряд часов — только приёмнику, который знает источник hb_watch (иначе он отклонил бы точки).
        val sendWatch = watch != null && features != null && FEATURE_WATCH in features
        if (sendWatch) total++

        // Сначала — то, что осталось в очереди с прошлых попыток (A-17).
        val sums = HashMap<String, Sums>()
        var stopped: String? = null
        var fromQueue = 0
        if (!dryRun && client != null) {
            val before = outbox.size
            stopped = drain(client, sums)
            fromQueue = before - outbox.size
            send.fromQueue = fromQueue
        }
        val dryClient = if (dryRun && features != null && FEATURE_DRY_RUN in features) client else null
        if (dryRun && client != null && features != null && FEATURE_DRY_RUN !in features) send.dryUnsupported = true
        val readT0 = System.currentTimeMillis()

        suspend fun step(key: String, title: String, block: suspend (Collected) -> TypeOutcome): TypeOutcome? {
            // ПК недоступен — новые данные не читаем: они и так лежат в источнике.
            if (stopped != null) return null
            onProgress(SyncProgress(done, total, title))
            val t0 = Instant.now()
            val c = Collected()
            var outdated = false
            val o = try {
                val read = block(c)
                if (features != null && c.deleted.isNotEmpty() && FEATURE_DELETED !in features) {
                    c.deleted.clear()
                    outdated = true
                }
                if (features != null && c.present.isNotEmpty() && FEATURE_PRESENT !in features) {
                    c.present.clear()
                    outdated = true
                }
                if (!dryRun && !c.isEmpty) {
                    if (outbox.bytes > Outbox.MAX_BYTES) {
                        build.queueFull = true
                        throw OutboxFullException()
                    }
                    val sizes = outbox.enqueue(key, batches(c, store.deviceId))
                    noteBuild(c, sizes)
                } else if (dryRun && !c.isEmpty) {
                    val bs = batches(c, store.deviceId)
                    noteBuild(c, bs.map { b ->
                        val json = ProtocolJson.encodeToString(b).toByteArray()
                        json.size.toLong() to PcClient.gzip(json).size.toLong()
                    })
                    if (preview != null && preview.size < PREVIEW_RECORDS) {
                        c.records.take(PREVIEW_RECORDS - preview.size).forEach { preview += PreviewJson.encodeToString(it) }
                    }
                    if (dryClient != null) dryCheck(dryClient, bs)
                }
                read
            } catch (e: CancellationException) {
                throw e
            } catch (e: PinMismatchException) {
                TypeOutcome(key, title, false, error = "отпечаток сертификата ПК изменился — сопрягите заново")
            } catch (e: PcHttpException) {
                TypeOutcome(key, title, false, error = (if (server) "сервер" else "ПК") + " ответил ${e.status} ${e.code}")
            } catch (e: OutboxFullException) {
                TypeOutcome(key, title, false, error = "очередь на телефоне переполнена — данные уйдут, когда " + (if (server) "сервер" else "ПК") + " примет очередь")
            } catch (e: Exception) {
                TypeOutcome(key, title, false, error = e.javaClass.simpleName)
            }
            var result = o.copy(records = c.records.size, points = c.pointCount, deletions = c.deleted.size)
            if (outdated) result = result.copy(receiverOutdated = true, reconciled = result.reconciled?.let { false })
            // Устаревший приёмник: отметку не сдвигаем — readChanges/getChanges вернут те же удаления в следующий раз.
            if (!dryRun && result.error == null && !result.receiverOutdated) {
                store.setLastSync(key, t0)
                if (result.reconciled == true) store.setLastReconcile(key, t0)
            }
            if (!dryRun && client != null && result.error == null) {
                stopped = drain(client, sums)
                val s = sums[key]
                if (s != null) {
                    result = result.copy(
                        accepted = s.accepted, duplicates = s.duplicates, rejected = s.rejected, deletedOnPc = s.deleted,
                        reconciled = if (s.reconcileRefused || s.outdated) result.reconciled?.let { false } else result.reconciled,
                        // Не error: данные типа уже в очереди, отметки и токен сдвинуты — повтор не поможет.
                        receiverOutdated = result.receiverOutdated || s.outdated, dropped = s.dropped,
                        droppedReason = s.dropError,
                    )
                }
                val left = outbox.entries().count { it.key == key }
                if (left > 0) result = result.copy(queued = left)
            }
            Log.i(TAG, "type=$key full=${result.full} records=${result.records} points=${result.points} accepted=${result.accepted} duplicates=${result.duplicates} rejected=${result.rejected} skipped=${result.skippedSamsung} deletions=${result.deletions} deletedOnPc=${result.deletedOnPc} reconciled=${result.reconciled} outdated=${result.receiverOutdated} queued=${result.queued} dropped=${result.dropped} error=${result.error}")
            outcomes += result
            done++
            return result
        }

        for (kind in sdkOrder) {
            val key = "sdk.${kind.name}"
            val last = store.lastSync(key)
            val type = kind.recordType
            val recon = type != null && reconcileDue(key)
            step(key, kind.titleRu) { c ->
                val readStart = Instant.now()
                val r = sdk.read(kind, from, if (recon) null else last?.minus(CHANGES_OVERLAP), c)
                val reconciled = if (!recon || type == null) null else if (r.complete && r.windowFrom != null)
                    present(c, SdkMapping.SOURCE, type, r.windowFrom, readStart, c.records.filter { it.type == type }.map { it.id })
                else false
                TypeOutcome(key, kind.titleRu, full = last == null || recon, reconciled = reconciled)
            }
        }
        if (hc != null) {
            for (spec in hcSpecs) {
                val key = "hc.${spec.id}"
                val last = store.lastSync(key)
                val skip = spec.sdkKind != null && spec.sdkKind in sdkKinds
                val type = spec.type
                val recon = type != null && reconcileDue(key)
                var newToken: String? = null
                val outcome = step(key, "Health Connect: ${spec.id}") { c ->
                    val readStart = Instant.now()
                    // Сверка — полное чтение по времени (новый токен изменений берётся там же).
                    val token = if (last == null || recon) null else store.hcToken(key)
                    val fallback = last?.minus(Duration.ofDays(3))?.let { maxOf(it, from) } ?: from
                    val r = hc.read(spec, from, fallback, token, skip, c)
                    newToken = r.token
                    val reconciled = if (!recon || type == null) null else if (r.complete && r.windowFrom != null)
                        present(c, HcSource.SOURCE, type, r.windowFrom, readStart, r.ids)
                    else false
                    TypeOutcome(key, "Health Connect: ${spec.id}", full = token == null, skippedSamsung = r.skippedSamsung,
                        unreadable = r.unreadable, reconciled = reconciled)
                }
                // Токен сдвигается вместе с отметкой: данные типа уже в очереди.
                if (!dryRun && outcome != null && outcome.error == null && !outcome.receiverOutdated) store.setHcToken(key, newToken)
            }
            if (hcSteps) {
                val key = "hc.Steps"
                val last = store.lastSync(key)
                step(key, "Health Connect: Steps (по дням)") { c ->
                    val zone = ZoneId.systemDefault()
                    val a = LocalDate.ofInstant(from, zone)
                    val fromDay = last?.let { maxOf(a, LocalDate.ofInstant(it, zone).minusDays(3)) } ?: a
                    hc.stepsDaily(fromDay, SdkKind.STEPS in sdkKinds, c)
                    TypeOutcome(key, "Health Connect: Steps (по дням)", full = last == null)
                }
            }
        }
        if (sendWatch && watch != null) {
            // Отметка — момент прихода точки на телефон: точка, пришедшая во время отправки, уйдёт в следующий раз.
            val key = WATCH_KEY
            val last = store.lastSync(key)
            step(key, "Заряд часов") { c ->
                collectWatch(watch.points, last?.toEpochMilli(), c)
                TypeOutcome(key, "Заряд часов", full = last == null)
            }
        }
        onProgress(SyncProgress(total, total, null))
        trace.read = ReadTrace(
            outcomes.map { TypeRead(it.key, it.title, it.records, it.points, it.error, it.full) },
            System.currentTimeMillis() - readT0, sdkStatus, stoppedBeforeRead = outcomes.isEmpty() && stopped != null,
        )
        build.queueBatches = outbox.size
        build.queueBytes = outbox.bytes
        trace.build = build
        send.left = if (dryRun) 0 else outbox.size
        send.stopped = stopped
        send.attempts = store.sendAttempts
        trace.send = send
        trace.confirm = confirm
        val report = SyncReport(dryRun, startedAt, sdkStatus, outcomes, pending = if (dryRun) 0 else outbox.size,
            fromQueue = fromQueue, stopped = stopped, retryLater = stopped == STOP_NETWORK || stopped == STOP_NETWORK_SERVER)
        if (!dryRun) store.lastSummary = report.summaryText()
        return report
    }

    /**
     * Отправляет очередь по порядку (docs/PROTOCOL.md «Очередь и повторы»). 200 — пакет удаляется из очереди;
     * сеть или 5xx (после повторов клиента) — остановка до следующей попытки; 401/409/смена отпечатка — остановка;
     * прочие 4xx — пакет удаляется с ошибкой. Возвращает причину остановки или null, если очередь ушла целиком.
     */
    private suspend fun drain(client: PcClient, sums: MutableMap<String, Sums>): String? {
        for (e in outbox.entries()) {
            val s = sums.getOrPut(e.key) { Sums() }
            val b = try {
                outbox.read(e)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.w(TAG, "outbox file unreadable, dropped: ${e.file.name} ${ex.javaClass.simpleName}")
                outbox.remove(e)
                // Данные пакета не потеряны: тип перечитается целиком (docs/PROTOCOL.md «Очередь и повторы»).
                store.clearLastSync(e.key)
                s.dropped++
                s.dropError = "файл очереди повреждён — тип будет прочитан заново"
                send.dropped++
                send.droppedReason = s.dropError
                continue
            }
            val t0 = System.currentTimeMillis()
            val r = try {
                client.send(b, store.sendAttempts)
            } catch (ex: PinMismatchException) {
                noteSend(client, t0, "pin_mismatch")
                return STOP_PIN
            } catch (ex: PcHttpException) {
                noteSend(client, t0, ex.code)
                when {
                    ex.status == 401 -> return stopUnauthorized(server)
                    ex.status == 409 -> return if (server) STOP_PROTO_SERVER else STOP_PROTO
                    PcClient.retryable(ex.status) -> return stopNetwork(server) // 5xx и 429: повтор позже
                    else -> {
                        Log.w(TAG, "batch ${b.batchId.take(8)} refused by PC: ${ex.status} ${ex.code}, dropped from outbox")
                        outbox.remove(e)
                        s.dropped++
                        s.dropError = "${ex.status} ${ex.code}"
                        send.dropped++
                        send.droppedReason = s.dropError
                        continue
                    }
                }
            } catch (ex: java.io.IOException) {
                noteSend(client, t0, ex.javaClass.simpleName)
                return stopNetwork(server)
            }
            noteSend(client, t0, null)
            send.sent++
            noteConfirm(r)
            outbox.remove(e)
            s.accepted += r.accepted
            s.duplicates += r.duplicates
            s.rejected += r.rejected
            s.deleted += r.deleted ?: 0
            if (r.errors.any { it.code == "reconcile_refused" }) s.reconcileRefused = true
            // Пакет с удалениями/сверкой, а в ответе нет поля deleted — приёмник старый и их проигнорировал:
            // забыть отметку типа, чтобы удаления прочитались и ушли снова.
            if ((b.deleted.isNotEmpty() || b.present.isNotEmpty()) && r.deleted == null) {
                s.outdated = true
                store.clearLastSync(e.key)
            }
            if (r.errors.isNotEmpty()) Log.w(TAG, "batch ${b.batchId.take(8)} rejected=${r.rejected} errors=${r.errors.size} first=${r.errors.firstOrNull()?.let { "${it.code}:${it.message}" }}")
        }
        return null
    }

    private fun noteBuild(c: Collected, sizes: List<Pair<Long, Long>>) {
        build.batches += sizes.size
        build.records += c.records.size
        build.points += c.pointCount
        build.rawBytes += sizes.sumOf { it.first }
        build.gzBytes += sizes.sumOf { it.second }
    }

    private fun noteSend(client: PcClient, t0: Long, code: String?) {
        send.lastHttp = client.lastHttp
        send.lastCode = code
        send.maxAttempt = maxOf(send.maxAttempt, client.lastAttempts)
        send.ms += System.currentTimeMillis() - t0
    }

    private fun noteConfirm(r: BatchResult) {
        confirm.accepted += r.accepted
        confirm.duplicates += r.duplicates
        confirm.rejected += r.rejected
        confirm.deleted += r.deleted ?: 0
        for ((t, n) in r.byType) {
            val a = confirm.byType.getOrPut(t) { IntArray3() }
            a.accepted += n.accepted
            a.duplicates += n.duplicates
            a.rejected += n.rejected
        }
        for (er in r.errors) {
            if (confirm.errors.size >= MAX_TRACE_ERRORS) break
            confirm.errors += ErrorItem(er.key, er.code, er.message?.take(200))
        }
    }

    /** Пробный прогон: пакеты на проверку в POST /v1/dry-run (ПК ничего не сохраняет), не больше [DRY_RUN_MAX_BATCHES]. */
    private fun dryCheck(client: PcClient, bs: List<OutBatch>) {
        for (b in bs) {
            if (send.dryChecked >= DRY_RUN_MAX_BATCHES || send.stopped != null) {
                send.dryUnchecked++
                continue
            }
            val t0 = System.currentTimeMillis()
            try {
                val r = client.dryRun(b)
                send.lastHttp = 200
                send.lastCode = null
                send.maxAttempt = maxOf(send.maxAttempt, 1)
                send.dryChecked++
                noteConfirm(r)
            } catch (e: PcHttpException) {
                send.lastHttp = e.status
                send.lastCode = e.code
                send.dryUnchecked++
            } catch (e: java.io.IOException) {
                send.lastHttp = 0
                send.lastCode = e.javaClass.simpleName
                send.dryUnchecked++
            } finally {
                send.ms += System.currentTimeMillis() - t0
            }
        }
    }

    companion object {
        private const val TAG = "HealthBridgeSync"
        const val FEATURE_DRY_RUN = "dry_run"
        const val DRY_RUN_MAX_BATCHES = 20
        const val PREVIEW_RECORDS = 5
        private const val MAX_TRACE_ERRORS = 20
        private val PreviewJson = kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = false }
        const val MAX_RECORDS = 500
        const val MAX_POINTS = 20_000
        private val CHANGES_OVERLAP: Duration = Duration.ofMinutes(10)
        const val STOP_NETWORK = "ПК не отвечает — пакеты ждут в очереди на телефоне и уйдут при следующей попытке."
        const val STOP_UNAUTHORIZED = "ПК не узнаёт телефон (отозван?) — сопрягите заново; пакеты ждут в очереди."
        const val STOP_PROTO = "Приёмник на ПК другой версии протокола — обновите его; пакеты ждут в очереди."
        const val STOP_NETWORK_SERVER = "Сервер не отвечает — пакеты ждут в очереди на телефоне и уйдут при следующей попытке."
        const val STOP_UNAUTHORIZED_SERVER = "Сервер не узнаёт телефон (отозван?) — сопрягите заново; пакеты ждут в очереди."
        const val STOP_PROTO_SERVER = "Приёмник на сервере другой версии протокола — обновите его; пакеты ждут в очереди."

        fun stopNetwork(server: Boolean) = if (server) STOP_NETWORK_SERVER else STOP_NETWORK
        fun stopUnauthorized(server: Boolean) = if (server) STOP_UNAUTHORIZED_SERVER else STOP_UNAUTHORIZED
        fun isUnauthorized(stopped: String?) = stopped == STOP_UNAUTHORIZED || stopped == STOP_UNAUTHORIZED_SERVER

        const val STOP_PIN = "Отпечаток сертификата ПК изменился — сопрягите заново; пакеты ждут в очереди."
        const val FEATURE_DELETED = "deleted"
        const val FEATURE_PRESENT = "present"
        /** S8: приёмник принимает источник `hb_watch` (docs/PROTOCOL.md, «Заряд часов»). */
        const val FEATURE_WATCH = "watch_battery"
        const val WATCH_KEY = "hb_watch.WATCH_BATTERY"
        const val WATCH_TYPE = "watch_battery"
        const val WATCH_SOURCE = "hb_watch"

        /** Точки заряда часов, пришедшие на телефон после [sinceMs], — в ряд `watch_battery` (docs/PROTOCOL.md). */
        fun collectWatch(points: List<io.github.maximiliandelesion.healthbridge.watch.WatchPoint>, sinceMs: Long?, c: Collected) {
            points.filter { sinceMs == null || it.receivedAtMs > sinceMs }.forEach {
                c.point(WATCH_TYPE, WATCH_SOURCE, null, "pct", Iso.of(Instant.ofEpochMilli(it.atMs)), it.level)
            }
        }
        const val OUTDATED_TEXT = "Приёмник на ПК устарел — перезапустите его (healthbridge receiver из обновлённой папки pc). " +
            "Удаления и сверка не отправлены и уйдут при следующей синхронизации."
        const val MAX_DELETED = 5000
        const val MAX_PRESENT_IDS = 20_000
        /** Как часто сверять удаления по типу (полное чтение окна). */
        val RECONCILE_EVERY: Duration = Duration.ofDays(7)
        /** Окно сверки начинается позже окна чтения: сессии точки SDK могут начинаться позже самой точки. */
        val PRESENT_MARGIN: Duration = Duration.ofDays(1)

        /** Сначала то, что входит в критерий S3: тренировки, сон, пульс. */
        val SDK_ORDER = listOf(
            SdkKind.EXERCISE, SdkKind.SLEEP, SdkKind.HEART_RATE, SdkKind.STEPS, SdkKind.ACTIVITY_SUMMARY,
            SdkKind.ENERGY_SCORE, SdkKind.BLOOD_OXYGEN, SdkKind.SKIN_TEMPERATURE, SdkKind.FLOORS_CLIMBED,
            SdkKind.BODY_COMPOSITION, SdkKind.WATER_INTAKE, SdkKind.NUTRITION, SdkKind.BLOOD_PRESSURE,
            SdkKind.BODY_TEMPERATURE, SdkKind.BLOOD_GLUCOSE,
        )

        /**
         * Пакеты по протоколу: записи — до 500 в пакете; ряды — отдельными пакетами, до 20 000 точек;
         * затем удаления (до 5000 в пакете) и сверка — каждая отдельным пакетом, после записей.
         */
        fun batches(c: Collected, deviceId: String, now: Instant = Instant.now()): List<OutBatch> {
            val sentAt = Iso.of(now)
            fun batch(records: List<OutRecord> = emptyList(), series: List<OutSeries> = emptyList()) =
                OutBatch(UUID.randomUUID().toString(), deviceId, sentAt, records, series)
            val out = ArrayList<OutBatch>()
            c.records.chunked(MAX_RECORDS).forEach { out += batch(records = it) }
            var cur = ArrayList<OutSeries>()
            var curPoints = 0
            for (s in c.series()) {
                var rest = s.points
                while (rest.isNotEmpty()) {
                    val room = MAX_POINTS - curPoints
                    if (room == 0) {
                        out += batch(series = cur)
                        cur = ArrayList()
                        curPoints = 0
                        continue
                    }
                    val part = rest.take(room)
                    cur += s.copy(points = part)
                    curPoints += part.size
                    rest = rest.drop(part.size)
                }
            }
            if (cur.isNotEmpty()) out += batch(series = cur)
            c.deleted.chunked(MAX_DELETED).forEach { out += batch().copy(deleted = it) }
            c.present.forEach { out += batch().copy(present = listOf(it)) }
            return out
        }
    }
}
