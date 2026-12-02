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
    val ok: Boolean get() = error == null && outcomes.none { it.error != null }

    fun summaryText(): String = buildString {
        append(if (dryRun) "Пробный прогон (ничего не отправлено)" else "Синхронизация")
        append(", ").append(startedAt.atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString().replace('T', ' '))
        append('\n').append("Samsung SDK: ").append(sdkStatus)
        error?.let { append('\n').append("Ошибка: ").append(it) }
        for (o in outcomes) {
            if (o.records == 0 && o.points == 0 && o.error == null && o.skippedSamsung == 0 && o.unreadable == 0) continue
            append('\n').append("• ").append(o.title).append(": ")
            val parts = buildList {
                if (o.records > 0) add("записей ${o.records}")
                if (o.points > 0) add("точек ${o.points}")
                if (!dryRun && (o.records > 0 || o.points > 0)) add("принято ${o.accepted}, повторов ${o.duplicates}" + if (o.rejected > 0) ", отклонено ${o.rejected}" else "")
                if (o.skippedSamsung > 0) add("пропущено записей Samsung Health ${o.skippedSamsung} (их отдаёт SDK)")
                if (o.unreadable > 0) add("не прочитано ${o.unreadable}")
                if (o.full) add("полная загрузка")
                o.error?.let { add("ошибка: $it") }
            }
            append(parts.joinToString("; "))
        }
        if (outcomes.all { it.records == 0 && it.points == 0 && it.error == null }) append('\n').append("Новых данных нет.")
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
    suspend fun run(dryRun: Boolean, onProgress: (SyncProgress) -> Unit): SyncReport {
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

        suspend fun step(key: String, title: String, block: suspend (Collected) -> TypeOutcome) {
            onProgress(SyncProgress(done, total, title))
            val t0 = Instant.now()
            val c = Collected()
            val o = try {
                val read = block(c)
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
            val result = o.copy(records = c.records.size, points = c.pointCount)
            if (!dryRun && result.error == null) store.setLastSync(key, t0)
            Log.i(TAG, "type=$key full=${result.full} records=${result.records} points=${result.points} accepted=${result.accepted} duplicates=${result.duplicates} rejected=${result.rejected} skipped=${result.skippedSamsung} error=${result.error}")
            outcomes += result
            done++
        }

        for (kind in sdkOrder) {
            val key = "sdk.${kind.name}"
            val last = store.lastSync(key)
            step(key, kind.titleRu) { c ->
                sdk.read(kind, from, last?.minus(CHANGES_OVERLAP), c)
                TypeOutcome(key, kind.titleRu, full = last == null)
            }
        }
        if (hc != null) {
            for (spec in hcSpecs) {
                val key = "hc.${spec.id}"
                val last = store.lastSync(key)
                val skip = spec.sdkKind != null && spec.sdkKind in sdkKinds
                var newToken: String? = null
                step(key, "Health Connect: ${spec.id}") { c ->
                    val token = if (last == null) null else store.hcToken(key)
                    val fallback = last?.minus(Duration.ofDays(3))?.let { maxOf(it, from) } ?: from
                    val r = hc.read(spec, from, fallback, token, skip, c)
                    newToken = r.token
                    TypeOutcome(key, "Health Connect: ${spec.id}", full = token == null, skippedSamsung = r.skippedSamsung, unreadable = r.unreadable)
                }
                if (!dryRun && outcomes.last().error == null) store.setHcToken(key, newToken)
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
        for (b in batches(c, store.deviceId)) {
            val r = client.send(b)
            acc += r.accepted
            dup += r.duplicates
            rej += r.rejected
            if (r.rejected > 0) Log.w(TAG, "batch ${b.batchId.take(8)} rejected=${r.rejected} first=${r.errors.firstOrNull()?.let { "${it.code}:${it.message}" }}")
        }
        return base.copy(accepted = acc, duplicates = dup, rejected = rej)
    }

    companion object {
        private const val TAG = "HealthBridgeSync"
        const val MAX_RECORDS = 500
        const val MAX_POINTS = 20_000
        private val CHANGES_OVERLAP: Duration = Duration.ofMinutes(10)

        /** Сначала то, что входит в критерий S3: тренировки, сон, пульс. */
        val SDK_ORDER = listOf(
            SdkKind.EXERCISE, SdkKind.SLEEP, SdkKind.HEART_RATE, SdkKind.STEPS, SdkKind.ACTIVITY_SUMMARY,
            SdkKind.ENERGY_SCORE, SdkKind.BLOOD_OXYGEN, SdkKind.SKIN_TEMPERATURE, SdkKind.FLOORS_CLIMBED,
            SdkKind.BODY_COMPOSITION, SdkKind.WATER_INTAKE, SdkKind.NUTRITION, SdkKind.BLOOD_PRESSURE,
            SdkKind.BODY_TEMPERATURE, SdkKind.BLOOD_GLUCOSE,
        )

        /** Пакеты по протоколу: записи — до 500 в пакете; ряды — отдельными пакетами, до 20 000 точек. */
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
            return out
        }
    }
}
