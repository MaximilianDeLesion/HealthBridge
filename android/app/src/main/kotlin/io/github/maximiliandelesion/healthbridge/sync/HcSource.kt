package io.github.maximiliandelesion.healthbridge.sync

import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.reflect.KClass

/**
 * Health Connect — второй источник (ТЗ A-1, A-7): записи других приложений. Записи Samsung Health пропускаются,
 * если SDK отдаёт тот же тип (docs/PROTOCOL.md, «Дедупликация с Health Connect»). Только чтение.
 */
class HcSource(private val client: HealthConnectClient) {

    /**
     * Тип Health Connect для синхронизации; [sdkKind] — тип SDK, который покрывает записи Samsung Health;
     * [type] — `type` записей на ПК (null — ряды: удаления и сверка по ним не передаются).
     */
    class Spec(
        val id: String,
        val cls: KClass<out Record>,
        val sdkKind: SdkKind?,
        val type: String?,
        val map: (Record, Collected) -> Unit,
    )

    /**
     * [complete] — тип прочитан по времени целиком с [windowFrom] без ошибок; [ids] — id всех прочитанных записей,
     * в том числе пропущенных копий Samsung Health (для сверки `present`).
     */
    data class Result(
        val token: String?, val read: Int, val skippedSamsung: Int, val unreadable: Int,
        val complete: Boolean = false, val windowFrom: Instant? = null, val ids: List<String> = emptyList(),
    )

    suspend fun grantedPermissions(): Set<String> = client.permissionController.getGrantedPermissions()

    fun permission(spec: Spec): String = HealthPermission.getReadPermission(spec.cls)

    /**
     * Читает тип в [out]. [token] = null — полное чтение с [from] и новый токен изменений; иначе изменения по
     * токену (истёк или не читается — перечитать с [fallbackFrom]). Возвращает новый токен.
     */
    suspend fun read(spec: Spec, from: Instant, fallbackFrom: Instant, token: String?, skipSamsung: Boolean, out: Collected): Result {
        val acc = Acc(skipSamsung)
        if (token != null) {
            try {
                var t: String = token
                while (true) {
                    val resp = client.getChanges(t)
                    if (resp.changesTokenExpired) return fullRead(spec, fallbackFrom, acc, out)
                    for (c in resp.changes) when (c) {
                        is UpsertionChange -> acc.take(spec, c.record, out)
                        is DeletionChange -> spec.type?.let { out.deleted += DeletedItem(SOURCE, it, c.recordId) }
                    }
                    t = resp.nextChangesToken
                    if (!resp.hasMore) break
                }
                return acc.result(t)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "getChanges failed for ${spec.id}: ${e.javaClass.simpleName}; re-reading by time")
                out.deleted.clear()
                return fullRead(spec, fallbackFrom, Acc(skipSamsung), out)
            }
        }
        return fullRead(spec, from, acc, out)
    }

    private inner class Acc(val skipSamsung: Boolean) {
        var read = 0
        var skipped = 0
        var unreadable = 0
        val ids = ArrayList<String>()

        fun take(spec: Spec, r: Record, out: Collected) {
            read++
            ids += r.metadata.id
            if (skipSamsung && r.metadata.dataOrigin.packageName in SAMSUNG_ORIGINS) {
                skipped++
                return
            }
            try {
                spec.map(r, out)
            } catch (e: Exception) {
                unreadable++
                Log.w(TAG, "record skipped (${spec.id}): ${e.javaClass.simpleName}")
            }
        }

        fun result(token: String?) = Result(token, read, skipped, unreadable)

        fun fullResult(token: String?, from: Instant) =
            Result(token, read, skipped, unreadable, complete = unreadable == 0, windowFrom = from, ids = ids.distinct())
    }

    private suspend fun fullRead(spec: Spec, from: Instant, acc: Acc, out: Collected): Result {
        val token = client.getChangesToken(ChangesTokenRequest(setOf(spec.cls)))
        val now = Instant.now().plus(Duration.ofMinutes(5))
        var a = from
        // Окнами по неделе: если Health Connect не может разобрать запись, теряется одно окно, а не весь тип.
        while (a < now) {
            val b = minOf(a.plus(WINDOW), now)
            try {
                var page: String? = null
                do {
                    @Suppress("UNCHECKED_CAST")
                    val resp = client.readRecords(
                        ReadRecordsRequest(
                            recordType = spec.cls as KClass<Record>,
                            timeRangeFilter = TimeRangeFilter.between(a, b),
                            pageSize = PAGE_SIZE,
                            pageToken = page,
                        )
                    )
                    for (r in resp.records) acc.take(spec, r, out)
                    page = resp.pageToken?.takeIf { it.isNotEmpty() }
                } while (page != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                acc.unreadable++
                Log.w(TAG, "window unreadable (${spec.id}): ${e.javaClass.simpleName}")
            }
            a = b
        }
        return acc.fullResult(token, from)
    }

    /**
     * Шаги — суточной суммой через агрегаты: часть записей шагов Health Connect не разбирает
     * (IllegalArgumentException при чтении). Берутся только источники, кроме Samsung Health, если [skipSamsung].
     */
    suspend fun stepsDaily(fromDay: LocalDate, skipSamsung: Boolean, out: Collected): Int {
        val range = TimeRangeFilter.between(fromDay.atStartOfDay(), LocalDateTime.now().plusMinutes(5))
        val all = client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(setOf(StepsRecord.COUNT_TOTAL), range, Period.ofDays(1))
        )
        val origins = all.flatMap { it.result.dataOrigins }.toSet()
            .filter { !skipSamsung || it.packageName !in SAMSUNG_ORIGINS }.toSet()
        if (origins.isEmpty()) return 0
        val groups = if (origins.size == all.flatMap { it.result.dataOrigins }.toSet().size) all else
            client.aggregateGroupByPeriod(AggregateGroupByPeriodRequest(setOf(StepsRecord.COUNT_TOTAL), range, Period.ofDays(1), origins))
        val zone = ZoneId.systemDefault()
        var n = 0
        for (g in groups) {
            val count = g.result[StepsRecord.COUNT_TOTAL] ?: continue
            if (count <= 0L) continue
            val day = g.startTime.toLocalDate()
            val start = day.atStartOfDay(zone).toOffsetDateTime()
            val end = day.plusDays(1).atStartOfDay(zone).toOffsetDateTime()
            out.add(
                OutRecord(
                    source = SOURCE, type = "steps", id = "daily:$day",
                    start = Iso.of(start.toInstant(), start.offset), end = Iso.of(end.toInstant(), end.offset),
                    values = values { num("count", count) },
                    originApp = g.result.dataOrigins.map { it.packageName }.sorted().joinToString(",").ifEmpty { null },
                )
            )
            n++
        }
        return n
    }

    companion object {
        private const val TAG = "HealthBridgeHc"
        const val SOURCE = "health_connect"
        val SAMSUNG_ORIGINS = setOf("com.sec.android.app.shealth")
        private const val PAGE_SIZE = 1000
        private val WINDOW: Duration = Duration.ofDays(7)

        private fun rec(r: Record, type: String, start: Instant, startOff: ZoneOffset?, end: Instant?, endOff: ZoneOffset?, v: kotlinx.serialization.json.JsonObject) =
            OutRecord(
                source = SOURCE, type = type, id = r.metadata.id,
                start = Iso.of(start, startOff), end = end?.let { Iso.of(it, endOff) }, values = v,
                device = r.metadata.device?.model, originApp = r.metadata.dataOrigin.packageName,
            )

        private fun sleepStage(stage: Int): String? = when (stage) {
            SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
            SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "awake"
            SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
            SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
            SleepSessionRecord.STAGE_TYPE_REM -> "rem"
            SleepSessionRecord.STAGE_TYPE_SLEEPING -> "sleeping"
            else -> null
        }

        private inline fun <reified T : Record> spec(
            id: String, sdkKind: SdkKind?, type: String?, noinline map: (T, Collected) -> Unit,
        ) = Spec(id, T::class, sdkKind, type) { r, out -> map(r as T, out) }

        /** Типы Health Connect, которые синхронизируются (кроме шагов — см. [stepsDaily]). */
        val specs: List<Spec> = listOf(
            spec<ExerciseSessionRecord>("ExerciseSession", SdkKind.EXERCISE, "exercise_session") { r, out ->
                val v = values {
                    str("sport", ExerciseSessionRecord.EXERCISE_TYPE_INT_TO_STRING_MAP[r.exerciseType] ?: "type_${r.exerciseType}")
                    str("title", r.title)
                    num("duration_s", Duration.between(r.startTime, r.endTime).toMillis() / 1000.0)
                    if (r.laps.isNotEmpty()) arr("laps", r.laps.mapIndexed { i, l ->
                        values {
                            num("index", i + 1)
                            str("start", Iso.of(l.startTime, r.startZoneOffset))
                            str("end", Iso.of(l.endTime, r.endZoneOffset))
                            num("duration_s", Duration.between(l.startTime, l.endTime).toMillis() / 1000.0)
                            num("distance_m", l.length?.inMeters)
                        }
                    })
                    if (r.segments.isNotEmpty()) arr("segments", r.segments.map { s ->
                        values {
                            str("start", Iso.of(s.startTime, r.startZoneOffset))
                            str("end", Iso.of(s.endTime, r.endZoneOffset))
                            num("duration_s", Duration.between(s.startTime, s.endTime).toMillis() / 1000.0)
                            num("segment_type", s.segmentType)
                            if (s.repetitions > 0) num("repetitions", s.repetitions)
                        }
                    })
                }
                out.add(rec(r, "exercise_session", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, v))
            },
            spec<SleepSessionRecord>("SleepSession", SdkKind.SLEEP, "sleep_session") { r, out ->
                val by = HashMap<String, Double>()
                val stages = r.stages.sortedBy { it.startTime }.mapNotNull { st ->
                    val name = sleepStage(st.stage) ?: return@mapNotNull null
                    by.merge(name, Duration.between(st.startTime, st.endTime).toMillis() / 1000.0, Double::plus)
                    values {
                        str("start", Iso.of(st.startTime, r.startZoneOffset))
                        str("end", Iso.of(st.endTime, r.endZoneOffset))
                        str("stage", name)
                    }
                }
                val v = values {
                    num("duration_s", Duration.between(r.startTime, r.endTime).toMillis() / 1000.0)
                    for (n in listOf("awake", "light", "deep", "rem", "sleeping")) num("${n}_s", by[n])
                    if (stages.isNotEmpty()) arr("stages", stages)
                }
                out.add(rec(r, "sleep_session", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, v))
            },
            spec<HeartRateRecord>("HeartRate", SdkKind.HEART_RATE, null) { r, out ->
                for (s in r.samples) out.point("heart_rate", SOURCE, null, "bpm", Iso.of(s.time, r.startZoneOffset), s.beatsPerMinute)
            },
            spec<OxygenSaturationRecord>("OxygenSaturation", SdkKind.BLOOD_OXYGEN, null) { r, out ->
                out.point("oxygen_saturation", SOURCE, null, "pct", Iso.of(r.time, r.zoneOffset), r.percentage.value)
            },
            spec<RestingHeartRateRecord>("RestingHeartRate", null, "resting_heart_rate") { r, out ->
                out.add(rec(r, "resting_heart_rate", r.time, r.zoneOffset, null, null, values { num("bpm", r.beatsPerMinute) }))
            },
            spec<HeartRateVariabilityRmssdRecord>("HeartRateVariabilityRmssd", null, "hrv_rmssd") { r, out ->
                out.add(rec(r, "hrv_rmssd", r.time, r.zoneOffset, null, null, values { num("rmssd_ms", r.heartRateVariabilityMillis) }))
            },
            spec<DistanceRecord>("Distance", SdkKind.ACTIVITY_SUMMARY, "distance") { r, out ->
                out.add(rec(r, "distance", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, values { num("distance_m", r.distance.inMeters) }))
            },
            spec<ActiveCaloriesBurnedRecord>("ActiveCaloriesBurned", SdkKind.ACTIVITY_SUMMARY, "active_calories_burned") { r, out ->
                out.add(rec(r, "active_calories_burned", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, values { num("energy_kcal", r.energy.inKilocalories) }))
            },
            spec<TotalCaloriesBurnedRecord>("TotalCaloriesBurned", SdkKind.ACTIVITY_SUMMARY, "total_calories_burned") { r, out ->
                out.add(rec(r, "total_calories_burned", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, values { num("energy_kcal", r.energy.inKilocalories) }))
            },
            spec<FloorsClimbedRecord>("FloorsClimbed", SdkKind.FLOORS_CLIMBED, "floors_climbed") { r, out ->
                out.add(rec(r, "floors_climbed", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, values { num("floors", r.floors) }))
            },
            spec<Vo2MaxRecord>("Vo2Max", null, "vo2max") { r, out ->
                out.add(rec(r, "vo2max", r.time, r.zoneOffset, null, null, values { num("vo2max_ml_kg_min", r.vo2MillilitersPerMinuteKilogram) }))
            },
            spec<RespiratoryRateRecord>("RespiratoryRate", null, "respiratory_rate") { r, out ->
                out.add(rec(r, "respiratory_rate", r.time, r.zoneOffset, null, null, values { num("rate_per_min", r.rate) }))
            },
            spec<WeightRecord>("Weight", SdkKind.BODY_COMPOSITION, "weight") { r, out ->
                out.add(rec(r, "weight", r.time, r.zoneOffset, null, null, values { num("weight_kg", r.weight.inKilograms) }))
            },
            spec<BodyFatRecord>("BodyFat", SdkKind.BODY_COMPOSITION, "body_fat") { r, out ->
                out.add(rec(r, "body_fat", r.time, r.zoneOffset, null, null, values { num("body_fat_pct", r.percentage.value) }))
            },
            spec<HydrationRecord>("Hydration", SdkKind.WATER_INTAKE, "hydration") { r, out ->
                out.add(rec(r, "hydration", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, values { num("volume_ml", r.volume.inMilliliters) }))
            },
            spec<NutritionRecord>("Nutrition", SdkKind.NUTRITION, "nutrition") { r, out ->
                val v = values {
                    str("title", r.name)
                    num("meal_type", r.mealType)
                    num("energy_kcal", r.energy?.inKilocalories)
                    num("protein_g", r.protein?.inGrams)
                    num("fat_g", r.totalFat?.inGrams)
                    num("saturated_fat_g", r.saturatedFat?.inGrams)
                    num("carbohydrate_g", r.totalCarbohydrate?.inGrams)
                    num("sugar_g", r.sugar?.inGrams)
                    num("fiber_g", r.dietaryFiber?.inGrams)
                    num("cholesterol_mg", r.cholesterol?.inMilligrams)
                    num("sodium_mg", r.sodium?.inMilligrams)
                    num("potassium_mg", r.potassium?.inMilligrams)
                }
                out.add(rec(r, "nutrition", r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset, v))
            },
            spec<BloodPressureRecord>("BloodPressure", SdkKind.BLOOD_PRESSURE, "blood_pressure") { r, out ->
                val v = values {
                    num("systolic_mmhg", r.systolic.inMillimetersOfMercury)
                    num("diastolic_mmhg", r.diastolic.inMillimetersOfMercury)
                }
                out.add(rec(r, "blood_pressure", r.time, r.zoneOffset, null, null, v))
            },
            spec<BodyTemperatureRecord>("BodyTemperature", SdkKind.BODY_TEMPERATURE, "body_temperature") { r, out ->
                out.add(rec(r, "body_temperature", r.time, r.zoneOffset, null, null, values { num("temp_c", r.temperature.inCelsius) }))
            },
            spec<BloodGlucoseRecord>("BloodGlucose", SdkKind.BLOOD_GLUCOSE, "blood_glucose") { r, out ->
                out.add(rec(r, "blood_glucose", r.time, r.zoneOffset, null, null, values { num("glucose_mmol_l", r.level.inMillimolesPerLiter) }))
            },
        )
    }
}
