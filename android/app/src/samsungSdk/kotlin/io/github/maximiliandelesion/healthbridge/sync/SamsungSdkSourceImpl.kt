package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import android.util.Log
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.data.ChangeType
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.data.entries.ExerciseSession
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.ChangedDataRequest
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.InstantTimeFilter
import com.samsung.android.sdk.health.data.request.LocalDateFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeGroup
import com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit
import com.samsung.android.sdk.health.data.request.Ordering
import com.samsung.android.sdk.health.data.request.ReadDataRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Чтение Samsung Health Data SDK в общий формат (ТЗ A-2, A-6, A-7). Только чтение, в Samsung Health не пишет. */
class SamsungSdkSourceImpl(context: Context) : SamsungSdkSource {
    private val appContext = context.applicationContext
    private var store: HealthDataStore? = null
    private var deviceNames: Map<String, String>? = null

    override val included: Boolean = true

    private fun store(): HealthDataStore = store ?: HealthDataService.getStore(appContext).also { store = it }

    override suspend fun grantedKinds(): Set<SdkKind> {
        val wanted = SdkKind.entries.associateBy { Permission.of(dataType(it), AccessType.READ) }
        val granted = store().getGrantedPermissions(wanted.keys)
        return wanted.filterKeys { it in granted }.values.toSet()
    }

    override suspend fun read(kind: SdkKind, from: Instant, changesSince: Instant?, out: Collected): SdkRead {
        val s = store()
        val names = deviceNames(s)
        fun meta(p: HealthDataPoint) = SdkMapping.Meta(
            uid = p.uid,
            appId = p.dataSource?.appId,
            device = p.dataSource?.deviceId?.let { names[it] },
            offset = p.zoneOffset,
        )
        return when (kind) {
            SdkKind.EXERCISE -> points(s, kind, from, changesSince, out, { DataTypes.EXERCISE.readDataRequestBuilder }, { DataTypes.EXERCISE.changedDataRequestBuilder }) { p ->
                val recordType = p.getValue(DataType.ExerciseType.EXERCISE_TYPE)?.name
                val title = p.getValue(DataType.ExerciseType.CUSTOM_TITLE)
                p.getValue(DataType.ExerciseType.SESSIONS).orEmpty().forEachIndexed { i, x ->
                    SdkMapping.exercise(exercise(meta(p), i, x, recordType, title), out)
                }
            }
            SdkKind.SLEEP -> points(s, kind, from, changesSince, out, { DataTypes.SLEEP.readDataRequestBuilder }, { DataTypes.SLEEP.changedDataRequestBuilder }) { p ->
                val score = p.getValue(DataType.SleepType.SLEEP_SCORE)
                val sessions = p.getValue(DataType.SleepType.SESSIONS).orEmpty()
                if (sessions.isEmpty()) {
                    val end = p.endTime ?: return@points
                    out.add(SdkMapping.sleep(SdkMapping.Sleep(meta(p), 0, p.startTime, end, p.getValue(DataType.SleepType.DURATION), score = score)))
                }
                sessions.forEachIndexed { i, x ->
                    val stages = x.stages.orEmpty().mapNotNull { st ->
                        val a = st.startTime ?: return@mapNotNull null
                        val b = st.endTime ?: return@mapNotNull null
                        SdkMapping.Stage(a, b, st.stage?.name)
                    }
                    out.add(SdkMapping.sleep(SdkMapping.Sleep(meta(p), i, x.startTime, x.endTime, x.duration, stages, if (i == 0) score else null)))
                }
            }
            SdkKind.HEART_RATE -> points(s, kind, from, changesSince, out, { DataTypes.HEART_RATE.readDataRequestBuilder }, { DataTypes.HEART_RATE.changedDataRequestBuilder }) { p ->
                val samples = p.getValue(DataType.HeartRateType.SERIES_DATA).orEmpty().map { it.startTime to it.heartRate }
                SdkMapping.seriesPoints("heart_rate", "bpm", meta(p), p.startTime, p.getValue(DataType.HeartRateType.HEART_RATE), samples, out)
            }
            SdkKind.BLOOD_OXYGEN -> points(s, kind, from, changesSince, out, { DataTypes.BLOOD_OXYGEN.readDataRequestBuilder }, { DataTypes.BLOOD_OXYGEN.changedDataRequestBuilder }) { p ->
                val samples = p.getValue(DataType.BloodOxygenType.SERIES_DATA).orEmpty().map { it.startTime to it.oxygenSaturation }
                SdkMapping.seriesPoints("oxygen_saturation", "pct", meta(p), p.startTime, p.getValue(DataType.BloodOxygenType.OXYGEN_SATURATION), samples, out)
            }
            SdkKind.SKIN_TEMPERATURE -> points(s, kind, from, changesSince, out, { DataTypes.SKIN_TEMPERATURE.readDataRequestBuilder }, { DataTypes.SKIN_TEMPERATURE.changedDataRequestBuilder }) { p ->
                val samples = p.getValue(DataType.SkinTemperatureType.SERIES_DATA).orEmpty().map { it.startTime to it.skinTemperature }
                SdkMapping.seriesPoints("skin_temperature", "c", meta(p), p.startTime, p.getValue(DataType.SkinTemperatureType.SKIN_TEMPERATURE), samples, out)
            }
            SdkKind.FLOORS_CLIMBED -> points(s, kind, from, changesSince, out, { DataTypes.FLOORS_CLIMBED.readDataRequestBuilder }, { DataTypes.FLOORS_CLIMBED.changedDataRequestBuilder }) { p ->
                out.add(SdkMapping.record(meta(p), "floors_climbed", p.startTime, p.endTime, values { num("floors", p.getValue(DataType.FloorsClimbedType.FLOOR)) }))
            }
            SdkKind.BODY_COMPOSITION -> points(s, kind, from, changesSince, out, { DataTypes.BODY_COMPOSITION.readDataRequestBuilder }, { DataTypes.BODY_COMPOSITION.changedDataRequestBuilder }) { p ->
                val v = values {
                    num("weight_kg", p.getValue(DataType.BodyCompositionType.WEIGHT))
                    num("height_cm", p.getValue(DataType.BodyCompositionType.HEIGHT))
                    num("body_fat_pct", p.getValue(DataType.BodyCompositionType.BODY_FAT))
                    num("body_fat_mass_kg", p.getValue(DataType.BodyCompositionType.BODY_FAT_MASS))
                    num("skeletal_muscle_pct", p.getValue(DataType.BodyCompositionType.SKELETAL_MUSCLE))
                    num("skeletal_muscle_mass_kg", p.getValue(DataType.BodyCompositionType.SKELETAL_MUSCLE_MASS))
                    num("muscle_mass_kg", p.getValue(DataType.BodyCompositionType.MUSCLE_MASS))
                    num("fat_free_mass_kg", p.getValue(DataType.BodyCompositionType.FAT_FREE_MASS))
                    num("total_body_water_kg", p.getValue(DataType.BodyCompositionType.TOTAL_BODY_WATER))
                    num("bmi", p.getValue(DataType.BodyCompositionType.BODY_MASS_INDEX))
                    num("bmr_kcal", p.getValue(DataType.BodyCompositionType.BASAL_METABOLIC_RATE))
                }
                out.add(SdkMapping.record(meta(p), "body_composition", p.startTime, null, v))
            }
            SdkKind.WATER_INTAKE -> points(s, kind, from, changesSince, out, { DataTypes.WATER_INTAKE.readDataRequestBuilder }, { DataTypes.WATER_INTAKE.changedDataRequestBuilder }) { p ->
                out.add(SdkMapping.record(meta(p), "hydration", p.startTime, p.endTime, values { num("volume_ml", p.getValue(DataType.WaterIntakeType.AMOUNT)) }))
            }
            SdkKind.NUTRITION -> points(s, kind, from, changesSince, out, { DataTypes.NUTRITION.readDataRequestBuilder }, { DataTypes.NUTRITION.changedDataRequestBuilder }) { p ->
                val v = values {
                    str("meal_type", p.getValue(DataType.NutritionType.MEAL_TYPE)?.name?.lowercase())
                    str("title", p.getValue(DataType.NutritionType.TITLE))
                    num("energy_kcal", p.getValue(DataType.NutritionType.CALORIES))
                    num("protein_g", p.getValue(DataType.NutritionType.PROTEIN))
                    num("fat_g", p.getValue(DataType.NutritionType.TOTAL_FAT))
                    num("saturated_fat_g", p.getValue(DataType.NutritionType.SATURATED_FAT))
                    num("carbohydrate_g", p.getValue(DataType.NutritionType.CARBOHYDRATE))
                    num("sugar_g", p.getValue(DataType.NutritionType.SUGAR))
                    num("fiber_g", p.getValue(DataType.NutritionType.DIETARY_FIBER))
                    num("cholesterol_mg", p.getValue(DataType.NutritionType.CHOLESTEROL))
                    num("sodium_mg", p.getValue(DataType.NutritionType.SODIUM))
                    num("potassium_mg", p.getValue(DataType.NutritionType.POTASSIUM))
                }
                out.add(SdkMapping.record(meta(p), "nutrition", p.startTime, p.endTime, v))
            }
            SdkKind.BLOOD_PRESSURE -> points(s, kind, from, changesSince, out, { DataTypes.BLOOD_PRESSURE.readDataRequestBuilder }, { DataTypes.BLOOD_PRESSURE.changedDataRequestBuilder }) { p ->
                val v = values {
                    num("systolic_mmhg", p.getValue(DataType.BloodPressureType.SYSTOLIC))
                    num("diastolic_mmhg", p.getValue(DataType.BloodPressureType.DIASTOLIC))
                    num("mean_mmhg", p.getValue(DataType.BloodPressureType.MEAN))
                    num("pulse_bpm", p.getValue(DataType.BloodPressureType.PULSE_RATE))
                }
                out.add(SdkMapping.record(meta(p), "blood_pressure", p.startTime, null, v))
            }
            SdkKind.BODY_TEMPERATURE -> points(s, kind, from, changesSince, out, { DataTypes.BODY_TEMPERATURE.readDataRequestBuilder }, { DataTypes.BODY_TEMPERATURE.changedDataRequestBuilder }) { p ->
                out.add(SdkMapping.record(meta(p), "body_temperature", p.startTime, null, values { num("temp_c", p.getValue(DataType.BodyTemperatureType.BODY_TEMPERATURE)) }))
            }
            SdkKind.BLOOD_GLUCOSE -> points(s, kind, from, changesSince, out, { DataTypes.BLOOD_GLUCOSE.readDataRequestBuilder }, { DataTypes.BLOOD_GLUCOSE.changedDataRequestBuilder }) { p ->
                out.add(SdkMapping.record(meta(p), "blood_glucose", p.startTime, null, values { num("glucose_mmol_l", p.getValue(DataType.BloodGlucoseType.GLUCOSE_LEVEL)) }))
            }
            SdkKind.ENERGY_SCORE -> SdkRead(energyScore(s, recentFrom(from, changesSince), out))
            SdkKind.STEPS -> SdkRead(steps(s, recentFrom(from, changesSince), out))
            SdkKind.ACTIVITY_SUMMARY -> SdkRead(activitySummary(s, recentFrom(from, changesSince), out))
        }
    }

    // --- Точки: полное чтение по времени или изменения (readChanges) ---

    private suspend fun points(
        s: HealthDataStore,
        kind: SdkKind,
        from: Instant,
        changesSince: Instant?,
        out: Collected,
        readBuilder: () -> ReadDataRequest.DualTimeBuilder<HealthDataPoint>,
        changesBuilder: () -> ChangedDataRequest.BasicBuilder<HealthDataPoint>,
        onPoint: (HealthDataPoint) -> Unit,
    ): SdkRead {
        if (changesSince != null) {
            try {
                // Удаление точки SDK -> удаление записи с id = uid (на ПК уходят и её сессии uid#2…).
                val onDelete: (String) -> Unit = { uid ->
                    kind.recordType?.let { out.deleted += DeletedItem(SdkMapping.SOURCE, it, uid) }
                }
                val seen = HashSet<String>()
                var n = readChanges(s, changesSince, changesBuilder, { p -> seen += p.uid; onPoint(p) }, onDelete)
                // Тренировки и сон с часов доходят до телефона с задержкой, и время их изменения в SDK может
                // оказаться раньше отметки — поэтому их последние дни перечитываются ещё и по времени (повторы
                // приёмник считает duplicates).
                if (kind in REREAD_KINDS) {
                    n += readByTime(s, maxOf(from, Instant.now().minus(REREAD_WINDOW)), readBuilder) { p ->
                        if (p.uid !in seen) onPoint(p)
                    }.points
                }
                return SdkRead(n)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // readChanges недоступен — перечитать по времени последние дни (удаления найдёт сверка).
                Log.w(TAG, "readChanges failed: ${e.javaClass.simpleName}; falling back to time range")
                out.deleted.clear()
            }
            return readByTime(s, maxOf(from, changesSince.minus(FALLBACK_DAYS)), readBuilder, onPoint)
        }
        return readByTime(s, from, readBuilder, onPoint)
    }

    private suspend fun readByTime(
        s: HealthDataStore, from: Instant,
        builder: () -> ReadDataRequest.DualTimeBuilder<HealthDataPoint>, onPoint: (HealthDataPoint) -> Unit,
    ): SdkRead {
        var n = 0
        var failed = 0
        var token: String? = null
        do {
            val b = builder()
                .setInstantTimeFilter(InstantTimeFilter.of(from, Instant.now().plus(Duration.ofMinutes(5))))
                .setOrdering(Ordering.ASC)
                .setPageSize(PAGE_SIZE)
            token?.let { b.setPageToken(it) }
            val resp = s.readData(b.build())
            for (p in resp.dataList) {
                n++
                if (!handle(p, onPoint)) failed++
            }
            token = resp.pageToken?.takeIf { it.isNotEmpty() }
        } while (token != null && n < MAX_POINTS)
        // Неполное чтение (ошибки разбора, упор в лимит) — сверку по нему не отправлять.
        return SdkRead(n, complete = failed == 0 && token == null, windowFrom = from)
    }

    private suspend fun readChanges(
        s: HealthDataStore, since: Instant,
        builder: () -> ChangedDataRequest.BasicBuilder<HealthDataPoint>, onPoint: (HealthDataPoint) -> Unit,
        onDelete: (String) -> Unit,
    ): Int {
        var n = 0
        var token: String? = null
        do {
            val b = builder().setChangeTimeFilter(InstantTimeFilter.since(since)).setPageSize(PAGE_SIZE)
            token?.let { b.setPageToken(it) }
            val resp = s.readChanges(b.build())
            for (c in resp.dataList) {
                n++
                when (c.changeType) {
                    ChangeType.UPSERT -> c.upsertDataPoint?.let { handle(it, onPoint) }
                    ChangeType.DELETE -> c.deleteDataUid?.takeIf { it.isNotEmpty() }?.let(onDelete)
                    else -> {}
                }
            }
            token = resp.pageToken?.takeIf { it.isNotEmpty() }
        } while (token != null && n < MAX_POINTS)
        return n
    }

    /** Одна точка с ошибкой разбора не останавливает чтение типа (в журнал — только класс исключения). */
    private fun handle(p: HealthDataPoint, onPoint: (HealthDataPoint) -> Unit): Boolean = try {
        onPoint(p)
        true
    } catch (e: Exception) {
        Log.w(TAG, "point skipped: ${e.javaClass.simpleName}")
        false
    }

    // --- Суточные агрегаты и Energy score ---

    private fun recentFrom(from: Instant, changesSince: Instant?): LocalDate {
        val zone = ZoneId.systemDefault()
        val a = LocalDate.ofInstant(from, zone)
        if (changesSince == null) return a
        val b = LocalDate.ofInstant(changesSince, zone).minusDays(AGGREGATE_LOOKBACK_DAYS)
        return maxOf(a, b)
    }

    private suspend fun energyScore(s: HealthDataStore, fromDay: LocalDate, out: Collected): Int {
        val zone = ZoneId.systemDefault()
        var n = 0
        var token: String? = null
        do {
            val b = DataTypes.ENERGY_SCORE.readDataRequestBuilder
                .setLocalDateFilter(LocalDateFilter.of(fromDay, LocalDate.now().plusDays(1)))
                .setOrdering(Ordering.ASC)
                .setPageSize(PAGE_SIZE)
            token?.let { b.setPageToken(it) }
            val resp = s.readData(b.build())
            for (p in resp.dataList) {
                n++
                handle(p) {
                    val day = LocalDate.ofInstant(p.startTime, p.zoneOffset ?: zone.rules.getOffset(p.startTime))
                    val score = p.getValue(DataType.EnergyScoreType.ENERGY_SCORE) ?: return@handle
                    out.add(SdkMapping.daily("energy_score", day, zone, values { num("score", score) }, withEnd = false)
                        .copy(originApp = p.dataSource?.appId))
                }
            }
            token = resp.pageToken?.takeIf { it.isNotEmpty() }
        } while (token != null)
        return n
    }

    private fun dayRange(fromDay: LocalDate): Pair<LocalTimeFilter, LocalTimeGroup> =
        LocalTimeFilter.of(fromDay.atStartOfDay(), LocalDateTime.now()) to LocalTimeGroup.of(LocalTimeGroupUnit.DAILY, 1)

    private suspend fun steps(s: HealthDataStore, fromDay: LocalDate, out: Collected): Int {
        val zone = ZoneId.systemDefault()
        val (f, g) = dayRange(fromDay)
        val list = s.aggregateData(DataType.StepsType.TOTAL.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList
        for (a in list) {
            val count = a.value ?: continue
            if (count <= 0L) continue
            val day = LocalDate.ofInstant(a.startTime, zone)
            out.add(SdkMapping.daily("steps", day, zone, values { num("count", count) }))
        }
        return list.size
    }

    private suspend fun activitySummary(s: HealthDataStore, fromDay: LocalDate, out: Collected): Int {
        val zone = ZoneId.systemDefault()
        val (f, g) = dayRange(fromDay)
        val byDay = sortedMapOf<LocalDate, ValuesBuilder>()
        fun day(t: Instant) = LocalDate.ofInstant(t, zone)
        val active = s.aggregateData(DataType.ActivitySummaryType.TOTAL_ACTIVE_TIME.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList
        for (a in active) a.value?.takeIf { !it.isZero }?.let { byDay.getOrPut(day(a.startTime)) { ValuesBuilder() }.num("active_time_s", it.seconds) }
        val activeKcal = s.aggregateData(DataType.ActivitySummaryType.TOTAL_ACTIVE_CALORIES_BURNED.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList
        for (a in activeKcal) a.value?.takeIf { it > 0f }?.let { byDay.getOrPut(day(a.startTime)) { ValuesBuilder() }.num("active_energy_kcal", it) }
        val totalKcal = s.aggregateData(DataType.ActivitySummaryType.TOTAL_CALORIES_BURNED.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList
        for (a in totalKcal) a.value?.takeIf { it > 0f }?.let { byDay.getOrPut(day(a.startTime)) { ValuesBuilder() }.num("total_energy_kcal", it) }
        val distance = s.aggregateData(DataType.ActivitySummaryType.TOTAL_DISTANCE.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList
        for (a in distance) a.value?.takeIf { it > 0f }?.let { byDay.getOrPut(day(a.startTime)) { ValuesBuilder() }.num("distance_m", it) }
        for ((d, v) in byDay) out.add(SdkMapping.daily("activity_summary", d, zone, v.build()))
        return byDay.size
    }

    // --- Тренировка SDK -> простой класс ---

    private fun exercise(meta: SdkMapping.Meta, index: Int, x: ExerciseSession, recordType: String?, title: String?): SdkMapping.Exercise {
        val swim = x.swimmingLog?.let { sl ->
            SdkMapping.Swim(
                poolLength = sl.poolLength,
                poolLengthUnit = sl.poolLengthUnit,
                totalDistanceM = sl.totalDistance,
                totalDuration = sl.totalDuration,
                lengths = sl.swimmingIntervals.orEmpty().map {
                    SdkMapping.SwimLength(it.duration, it.strokeCount, it.interval, it.strokeType?.name)
                },
            )
        }
        val hrLog = x.log.orEmpty().mapNotNull { l ->
            val t = l.timestamp ?: return@mapNotNull null
            val hr = l.heartRate ?: return@mapNotNull null
            t to hr
        }
        return SdkMapping.Exercise(
            meta = meta,
            index = index,
            sport = x.exerciseType?.name ?: recordType,
            title = x.customTitle ?: title,
            start = x.startTime,
            end = x.endTime,
            duration = x.duration,
            distanceM = x.distance,
            energyKcal = x.calories,
            meanHr = x.meanHeartRate,
            maxHr = x.maxHeartRate,
            minHr = x.minHeartRate,
            meanSpeed = x.meanSpeed,
            maxSpeed = x.maxSpeed,
            meanCadence = x.meanCadence,
            maxCadence = x.maxCadence,
            meanPower = x.meanPower,
            maxPower = x.maxPower,
            altitudeGain = x.altitudeGain,
            altitudeLoss = x.altitudeLoss,
            count = x.count,
            countType = x.countType?.name,
            vo2max = x.vo2Max,
            autoDetected = x.autoDetected,
            swim = swim,
            heartRateLog = hrLog,
        )
    }

    /** Имена своих устройств (часы, телефон) по id источника; без имён — устройство не указывается. */
    private suspend fun deviceNames(s: HealthDataStore): Map<String, String> = deviceNames ?: withContext(Dispatchers.IO) {
        runCatching {
            s.getDeviceManager().getOwnDevicesAsync().get(10, TimeUnit.SECONDS)
                .mapNotNull { d -> (d.name ?: d.model)?.let { d.id to it } }.toMap()
        }.getOrDefault(emptyMap())
    }.also { deviceNames = it }

    private fun dataType(kind: SdkKind): DataType = when (kind) {
        SdkKind.EXERCISE -> DataTypes.EXERCISE
        SdkKind.SLEEP -> DataTypes.SLEEP
        SdkKind.HEART_RATE -> DataTypes.HEART_RATE
        SdkKind.BLOOD_OXYGEN -> DataTypes.BLOOD_OXYGEN
        SdkKind.SKIN_TEMPERATURE -> DataTypes.SKIN_TEMPERATURE
        SdkKind.ENERGY_SCORE -> DataTypes.ENERGY_SCORE
        SdkKind.STEPS -> DataTypes.STEPS
        SdkKind.ACTIVITY_SUMMARY -> DataTypes.ACTIVITY_SUMMARY
        SdkKind.FLOORS_CLIMBED -> DataTypes.FLOORS_CLIMBED
        SdkKind.BODY_COMPOSITION -> DataTypes.BODY_COMPOSITION
        SdkKind.WATER_INTAKE -> DataTypes.WATER_INTAKE
        SdkKind.NUTRITION -> DataTypes.NUTRITION
        SdkKind.BLOOD_PRESSURE -> DataTypes.BLOOD_PRESSURE
        SdkKind.BODY_TEMPERATURE -> DataTypes.BODY_TEMPERATURE
        SdkKind.BLOOD_GLUCOSE -> DataTypes.BLOOD_GLUCOSE
    }

    companion object {
        private const val TAG = "HealthBridgeSdk"
        private const val PAGE_SIZE = 500
        /** Предохранитель на тип за одну синхронизацию. */
        private const val MAX_POINTS = 200_000
        private val FALLBACK_DAYS: Duration = Duration.ofDays(3)
        private val REREAD_KINDS = setOf(SdkKind.EXERCISE, SdkKind.SLEEP)
        private val REREAD_WINDOW: Duration = Duration.ofDays(2)
        private const val AGGREGATE_LOOKBACK_DAYS = 3L
    }
}
