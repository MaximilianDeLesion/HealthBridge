package io.github.maximiliandelesion.healthbridge.sync

import android.util.Log
import androidx.health.connect.client.HealthConnectClient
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
    val error: String? = null,
)

data class SyncProgress(val done: Int, val total: Int, val title: String?)

data class SyncReport(
    val dryRun: Boolean,
    val startedAt: Instant,
    val sdkStatus: String,
    val outcomes: List<TypeOutcome>,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null && outcomes.none { it.error != null } && !receiverOutdated

    val receiverOutdated: Boolean get() = outcomes.any { it.receiverOutdated }

    fun summaryText(): String = buildString {
        append(if (dryRun) "Пробный прогон (ничего не отправлено)" else "Синхронизация")
        append(", ").append(startedAt.atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString().replace('T', ' '))
        append('\n').append("Samsung SDK: ").append(sdkStatus)
        error?.let { append('\n').append("Ошибка: ").append(it) }
        if (receiverOutdated) append('\n').append(SyncEngine.OUTDATED_TEXT)
        for (o in outcomes) {
            if (o.records == 0 && o.points == 0 && o.error == null && o.skippedSamsung == 0 && o.unreadable == 0 &&
                o.deletions == 0 && o.deletedOnPc == 0 && o.reconciled != false) continue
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
                if (o.full) add("полная загрузка")
                o.error?.let { add("ошибка: $it") }
            }
            append(parts.joinToString("; "))
        }
        if (outcomes.all { it.records == 0 && it.points == 0 && it.deletions == 0 && it.deletedOnPc == 0 && it.error == null }) {
            append('\n').append("Новых данных нет.")
        }
    }
}

/**
 * Синхронизация «телефон → ПК» (ТЗ A-6…A-9, A-16): Samsung Health Data SDK — основной источник,
 * Health Connect — данные других приложений. Отметка типа сдвигается только после успешной отправки.
 */
class SyncEngine(
    private val store: SyncStore,
    private val sdk: SamsungSdkSource,
    private val hcClient: HealthConnectClient?,
) {
    /**
     * [forceReconcile] — сверить удаления по всем типам-записям сейчас (кнопка); иначе сверка типа раз в
     * [RECONCILE_EVERY]. Сверка = полное чтение окна [days] дней и список id (`present`).
     */
    suspend fun run(dryRun: Boolean, forceReconcile: Boolean = false, onProgress: (SyncProgress) -> Unit): SyncReport {
        val startedAt = Instant.now()
        val link = store.pc
        if (link == null && !dryRun) return SyncReport(dryRun, startedAt, "—", emptyList(), "ПК не сопряжён")
        val client = link?.let { PcClient(it.host, it.port, it.fp, it.token) }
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
        val total = sdkOrder.size + hcSpecs.size + (if (hcSteps) 1 else 0)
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
        val features: Set<String>? = if (dryRun || client == null) null else try {
            client.hello().features.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null // не ответил — узнаем по ответу на пакет
        }

        suspend fun step(key: String, title: String, block: suspend (Collected) -> TypeOutcome) {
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
                if (dryRun || c.isEmpty) read else sendAll(client!!, c, read)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PinMismatchException) {
                TypeOutcome(key, title, false, error = "отпечаток сертификата ПК изменился — сопрягите заново")
            } catch (e: PcHttpException) {
                TypeOutcome(key, title, false, error = "ПК ответил ${e.status} ${e.code}")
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
            Log.i(TAG, "type=$key full=${result.full} records=${result.records} points=${result.points} accepted=${result.accepted} duplicates=${result.duplicates} rejected=${result.rejected} skipped=${result.skippedSamsung} deletions=${result.deletions} deletedOnPc=${result.deletedOnPc} reconciled=${result.reconciled} outdated=${result.receiverOutdated} error=${result.error}")
            outcomes += result
            done++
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
                step(key, "Health Connect: ${spec.id}") { c ->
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
                if (!dryRun && outcomes.last().error == null && !outcomes.last().receiverOutdated) store.setHcToken(key, newToken)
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
        onProgress(SyncProgress(total, total, null))
        val report = SyncReport(dryRun, startedAt, sdkStatus, outcomes)
        if (!dryRun) store.lastSummary = report.summaryText()
        return report
    }

    private suspend fun sendAll(client: PcClient, c: Collected, base: TypeOutcome): TypeOutcome {
        var acc = 0
        var dup = 0
        var rej = 0
        var del = 0
        var reconciled = base.reconciled
        var outdated = false
        for (b in batches(c, store.deviceId)) {
            val r = client.send(b)
            // Пакет с удалениями/сверкой, а в ответе нет поля deleted — приёмник старый и их проигнорировал.
            if ((b.deleted.isNotEmpty() || b.present.isNotEmpty()) && r.deleted == null) outdated = true
            acc += r.accepted
            dup += r.duplicates
            rej += r.rejected
            del += r.deleted ?: 0
            if (r.errors.any { it.code == "reconcile_refused" }) reconciled = false
            if (r.errors.isNotEmpty()) Log.w(TAG, "batch ${b.batchId.take(8)} rejected=${r.rejected} errors=${r.errors.size} first=${r.errors.firstOrNull()?.let { "${it.code}:${it.message}" }}")
        }
        return base.copy(accepted = acc, duplicates = dup, rejected = rej, deletedOnPc = del,
            reconciled = if (outdated) reconciled?.let { false } else reconciled, receiverOutdated = outdated)
    }

    companion object {
        private const val TAG = "HealthBridgeSync"
        const val MAX_RECORDS = 500
        const val MAX_POINTS = 20_000
        private val CHANGES_OVERLAP: Duration = Duration.ofMinutes(10)
        const val FEATURE_DELETED = "deleted"
        const val FEATURE_PRESENT = "present"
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
