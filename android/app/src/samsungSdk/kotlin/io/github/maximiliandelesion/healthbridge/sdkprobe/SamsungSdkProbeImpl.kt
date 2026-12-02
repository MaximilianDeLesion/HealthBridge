package io.github.maximiliandelesion.healthbridge.sdkprobe

import android.app.Activity
import android.content.Context
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.data.entries.ExerciseSession
import com.samsung.android.sdk.health.data.error.ErrorCode
import com.samsung.android.sdk.health.data.error.HealthDataException
import com.samsung.android.sdk.health.data.error.ResolvablePlatformException
import com.samsung.android.sdk.health.data.helper.SdkVersion
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.InstantTimeFilter
import com.samsung.android.sdk.health.data.request.LocalDateFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeGroup
import com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit
import com.samsung.android.sdk.health.data.request.Ordering
import com.samsung.android.sdk.health.data.request.ReadDataRequest
import io.github.maximiliandelesion.healthbridge.report.ReportFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Modifier
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

private typealias DualReadable = DataType.Readable<HealthDataPoint, ReadDataRequest.DualTimeBuilder<HealthDataPoint>>

/** Проба Samsung Health Data SDK. Только чтение; в отчёт идут счётчики и названия, не значения. */
class SamsungSdkProbeImpl(context: Context) : SamsungSdkProbe {
    private val appContext = context.applicationContext
    private var store: HealthDataStore? = null
    private var lastResolvable: ResolvablePlatformException? = null

    override val included: Boolean = true
    override val sdkVersion: String? = runCatching { SdkVersion.getVersionName() }.getOrNull()

    private fun store(): HealthDataStore = store ?: HealthDataService.getStore(appContext).also { store = it }

    override suspend fun checkConnection(): SdkConnection = connect { s ->
        s.getGrantedPermissions(READ_PERMISSIONS)
    }

    override suspend fun requestPermissions(activity: Activity): SdkConnection = connect { s ->
        val granted = s.getGrantedPermissions(READ_PERMISSIONS)
        val missing = READ_PERMISSIONS - granted
        if (missing.isEmpty()) granted else s.requestPermissions(missing, activity)
    }

    override fun resolveConnectionError(activity: Activity): Boolean {
        val e = lastResolvable?.takeIf { it.hasResolution } ?: return false
        return runCatching { e.resolve(activity) }.isSuccess
    }

    private suspend fun connect(block: suspend (HealthDataStore) -> Set<Permission>): SdkConnection {
        lastResolvable = null
        return try {
            val granted = withTimeout(CALL_TIMEOUT_MS) { block(store()) }
            SdkConnection(
                status = SdkConnectionStatus.CONNECTED,
                granted = READ_PERMISSIONS.filter { it in granted }.map { it.dataType.name },
                missing = READ_PERMISSIONS.filter { it !in granted }.map { it.dataType.name },
            )
        } catch (e: TimeoutCancellationException) {
            SdkConnection(SdkConnectionStatus.ERROR, error = "Timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResolvablePlatformException) {
            lastResolvable = e
            SdkConnection(SdkConnectionStatus.ERROR, errorText(e), messageOf(e), resolvable = e.hasResolution)
        } catch (e: Exception) {
            SdkConnection(SdkConnectionStatus.ERROR, errorText(e), messageOf(e))
        }
    }

    override suspend fun scan(onProgress: (done: Int, total: Int, title: String?) -> Unit): SdkScanResult {
        val s = store()
        val exercise = ExerciseAcc()
        val probes: List<Pair<String, suspend () -> SdkTypeEntry>> = listOf(
            "Тренировки" to { readDualType(s, "exercise", "Тренировки", DataTypes.EXERCISE) { exercise.add(it) } },
            "Сон" to { readSleep(s) },
            "Пульс" to { readSeriesType(s, "heart_rate", "Пульс", DataTypes.HEART_RATE) { it.getValue(DataType.HeartRateType.SERIES_DATA) } },
            "SpO2" to { readSeriesType(s, "blood_oxygen", "Насыщение кислородом (SpO2)", DataTypes.BLOOD_OXYGEN) { it.getValue(DataType.BloodOxygenType.SERIES_DATA) } },
            "Температура кожи" to { readSeriesType(s, "skin_temperature", "Температура кожи", DataTypes.SKIN_TEMPERATURE) { it.getValue(DataType.SkinTemperatureType.SERIES_DATA) } },
            "Energy score" to { readEnergyScore(s) },
            "Шаги" to { readDailyAggregate(s, "steps", "Шаги (по дням)") { f, g ->
                s.aggregateData(DataType.StepsType.TOTAL.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList.map { ((it.value ?: 0L) > 0L) to it.startTime }
            } },
            "Сводка активности" to { readDailyAggregate(s, "activity_summary", "Сводка активности (по дням)") { f, g ->
                s.aggregateData(DataType.ActivitySummaryType.TOTAL_ACTIVE_TIME.requestBuilder.setLocalTimeFilterWithGroup(f, g).build()).dataList.map { (((it.value?.seconds) ?: 0L) > 0L) to it.startTime }
            } },
            "Этажи" to { readDualType(s, "floors_climbed", "Этажи", DataTypes.FLOORS_CLIMBED) },
            "Давление" to { readDualType(s, "blood_pressure", "Давление", DataTypes.BLOOD_PRESSURE) },
            "Глюкоза" to { readDualType(s, "blood_glucose", "Глюкоза", DataTypes.BLOOD_GLUCOSE) },
            "Состав тела" to { readDualType(s, "body_composition", "Состав тела", DataTypes.BODY_COMPOSITION) },
            "Температура тела" to { readDualType(s, "body_temperature", "Температура тела", DataTypes.BODY_TEMPERATURE) },
            "Вода" to { readDualType(s, "water_intake", "Вода", DataTypes.WATER_INTAKE) },
            "Питание" to { readDualType(s, "nutrition", "Питание", DataTypes.NUTRITION) },
            "Апноэ сна" to { readDualType(s, "sleep_apnea", "Апноэ сна", DataTypes.SLEEP_APNEA) },
            "Нерегулярный ритм" to { readDualType(s, "irregular_heart_rhythm", "Уведомления о нерегулярном ритме", DataTypes.IRREGULAR_HEART_RHYTHM_NOTIFICATION) },
        )
        val types = mutableListOf<SdkTypeEntry>()
        probes.forEachIndexed { i, (title, probe) ->
            onProgress(i, probes.size, title)
            types += probe()
        }
        onProgress(probes.size, probes.size, null)
        return SdkScanResult(types = types, sports = exercise.sports(), multiSessionExercises = exercise.multiSession)
    }

    // --- Чтение по типам ---

    private class ReadStats(var count: Int = 0, var first: Instant? = null, var last: Instant? = null, var truncated: Boolean = false) {
        val origins = HashMap<String, Int>()
    }

    /** Читает все записи типа (по возрастанию времени) с лимитом; onPoint вызывается для каждой записи. */
    private suspend fun readAll(s: HealthDataStore, type: DualReadable, onPoint: (HealthDataPoint) -> Unit): ReadStats {
        val st = ReadStats()
        var token: String? = null
        do {
            val b = type.readDataRequestBuilder
                .setInstantTimeFilter(InstantTimeFilter.of(FROM, Instant.now()))
                .setOrdering(Ordering.ASC)
                .setPageSize(PAGE_SIZE)
            token?.let { b.setPageToken(it) }
            val resp = s.readData(b.build())
            for (p in resp.dataList) {
                st.count++
                val t = p.startTime
                if (st.first == null) st.first = t
                st.last = t
                p.dataSource?.appId?.let { st.origins.merge(it, 1, Int::plus) }
                runCatching { onPoint(p) }
            }
            token = resp.pageToken?.takeIf { it.isNotEmpty() }
            if (token != null && st.count >= MAX_RECORDS) {
                st.truncated = true
                break
            }
        } while (token != null)
        if (st.truncated) {
            // Последнюю запись берём отдельным запросом по убыванию.
            runCatching {
                val r = s.readData(
                    type.readDataRequestBuilder
                        .setInstantTimeFilter(InstantTimeFilter.of(FROM, Instant.now()))
                        .setOrdering(Ordering.DESC).setLimit(1).build()
                )
                r.dataList.firstOrNull()?.startTime?.let { st.last = it }
            }
        }
        return st
    }

    private suspend fun guarded(id: String, title: String, block: suspend () -> SdkTypeEntry): SdkTypeEntry = try {
        withTimeout(TYPE_TIMEOUT_MS) { block() }
    } catch (e: TimeoutCancellationException) {
        SdkTypeEntry(id, title, SdkTypeStatus.ERROR, error = "Timeout")
    } catch (e: CancellationException) {
        throw e
    } catch (e: HealthDataException) {
        val status = if (e.errorCode == ErrorCode.ERR_NO_USER_PERMISSION) SdkTypeStatus.NO_PERMISSION else SdkTypeStatus.ERROR
        SdkTypeEntry(id, title, status, error = errorText(e))
    } catch (e: Exception) {
        SdkTypeEntry(id, title, SdkTypeStatus.ERROR, error = errorText(e))
    }

    private fun entry(id: String, title: String, st: ReadStats, details: Map<String, String> = emptyMap()) = SdkTypeEntry(
        id = id,
        title = title,
        status = if (st.count > 0) SdkTypeStatus.HAS_DATA else SdkTypeStatus.EMPTY,
        records = st.count,
        truncated = st.truncated,
        firstDate = st.first?.let(ReportFormatter::utcDate),
        lastDate = st.last?.let(ReportFormatter::utcDate),
        details = if (st.count > 0) details else emptyMap(),
        origins = st.origins.entries.sortedByDescending { it.value }.take(6).associate { it.key to it.value },
    )

    private suspend fun readDualType(
        s: HealthDataStore, id: String, title: String, type: DualReadable,
        onPoint: (HealthDataPoint) -> Unit = {},
    ) = guarded(id, title) { entry(id, title, readAll(s, type, onPoint)) }

    private suspend fun readSeriesType(
        s: HealthDataStore, id: String, title: String, type: DualReadable,
        series: (HealthDataPoint) -> List<*>?,
    ) = guarded(id, title) {
        var withSeries = 0
        val st = readAll(s, type) { if (!series(it).isNullOrEmpty()) withSeries++ }
        entry(id, title, st, mapOf("с рядом" to withSeries.toString()))
    }

    private suspend fun readSleep(s: HealthDataStore) = guarded("sleep", "Сон") {
        var withStages = 0
        var withScore = 0
        var multi = 0
        val stageTypes = sortedSetOf<String>()
        val st = readAll(s, DataTypes.SLEEP) { p ->
            val sessions = p.getValue(DataType.SleepType.SESSIONS).orEmpty()
            if (sessions.size > 1) multi++
            val stages = sessions.flatMap { it.stages.orEmpty() }
            if (stages.isNotEmpty()) withStages++
            stages.mapNotNullTo(stageTypes) { it.stage?.name }
            if (runCatching { p.getValue(DataType.SleepType.SLEEP_SCORE) }.getOrNull() != null) withScore++
        }
        entry(
            "sleep", "Сон", st,
            buildMap {
                put("с фазами", withStages.toString())
                if (stageTypes.isNotEmpty()) put("фазы", stageTypes.joinToString("/"))
                put("с оценкой сна", withScore.toString())
                if (multi > 0) put("с несколькими сессиями", multi.toString())
            },
        )
    }

    private suspend fun readEnergyScore(s: HealthDataStore) = guarded("energy_score", "Energy score") {
        val st = ReadStats()
        var token: String? = null
        do {
            val b = DataTypes.ENERGY_SCORE.readDataRequestBuilder
                .setLocalDateFilter(LocalDateFilter.of(FROM_DATE, LocalDate.now().plusDays(1)))
                .setOrdering(Ordering.ASC)
                .setPageSize(PAGE_SIZE)
            token?.let { b.setPageToken(it) }
            val resp = s.readData(b.build())
            for (p in resp.dataList) {
                st.count++
                if (st.first == null) st.first = p.startTime
                st.last = p.startTime
                p.dataSource?.appId?.let { st.origins.merge(it, 1, Int::plus) }
            }
            token = resp.pageToken?.takeIf { it.isNotEmpty() }
        } while (token != null && st.count < MAX_RECORDS)
        entry("energy_score", "Energy score", st)
    }

    /** Агрегат по дням, кусками по году: число дней с ненулевым значением и период. */
    private suspend fun readDailyAggregate(
        s: HealthDataStore, id: String, title: String,
        query: suspend (LocalTimeFilter, LocalTimeGroup) -> List<Pair<Boolean, Instant>>,
    ) = guarded(id, title) {
        val st = ReadStats()
        val now = LocalDateTime.now()
        var from = FROM_DATE.atStartOfDay()
        val group = LocalTimeGroup.of(LocalTimeGroupUnit.DAILY, 1)
        while (from < now) {
            val to = minOf(from.plusYears(1), now)
            for ((nonZero, start) in query(LocalTimeFilter.of(from, to), group)) {
                if (!nonZero) continue
                st.count++
                if (st.first == null || start < st.first) st.first = start
                if (st.last == null || start > st.last) st.last = start
            }
            from = to
        }
        entry(id, title, st).copy(unit = "дн.")
    }

    // --- Тренировки: подробности по видам спорта ---

    private class SportAcc(val sport: String) {
        var sessions = 0
        var first: Instant? = null
        var last: Instant? = null
        var withSwimmingLog = 0
        var withSwimIntervals = 0
        var swimIntervals = 0
        var swimIntervalGroups = 0
        val strokeTypes = sortedSetOf<String>()
        var withPoolLength = 0
        val poolLengthUnits = sortedSetOf<String>()
        var withSwimTotals = 0
        var withLog = 0
        val logFields = sortedSetOf<String>()
        var withRoute = 0
        var withVo2Max = 0
        var withHeartRate = 0
        var withDistance = 0
        var withCount = 0
        val countTypes = sortedSetOf<String>()
        var withCadence = 0
        var withPower = 0
        var autoDetected = 0

        fun toEntry() = SportEntry(
            sport, sessions, first?.let(ReportFormatter::utcDate), last?.let(ReportFormatter::utcDate),
            withSwimmingLog, withSwimIntervals, swimIntervals, swimIntervalGroups, strokeTypes.toList(),
            withPoolLength, poolLengthUnits.toList(), withSwimTotals, withLog, logFields.toList(), withRoute,
            withVo2Max, withHeartRate, withDistance, withCount, countTypes.toList(), withCadence, withPower, autoDetected,
        )
    }

    private class ExerciseAcc {
        private val bySport = HashMap<String, SportAcc>()
        var multiSession = 0

        fun add(p: HealthDataPoint) {
            val recordType = runCatching { p.getValue(DataType.ExerciseType.EXERCISE_TYPE)?.name }.getOrNull()
            val sessions = runCatching { p.getValue(DataType.ExerciseType.SESSIONS) }.getOrNull().orEmpty()
            if (sessions.size > 1) multiSession++
            if (sessions.isEmpty()) {
                val acc = bySport.getOrPut(recordType ?: "UNKNOWN") { SportAcc(recordType ?: "UNKNOWN") }
                acc.sessions++
                acc.touch(p.startTime)
            }
            for (session in sessions) addSession(session, recordType)
        }

        private fun SportAcc.touch(t: Instant?) {
            t ?: return
            if (first == null || t < first) first = t
            if (last == null || t > last) last = t
        }

        private fun addSession(x: ExerciseSession, recordType: String?) {
            val sport = x.exerciseType?.name ?: recordType ?: "UNKNOWN"
            val a = bySport.getOrPut(sport) { SportAcc(sport) }
            a.sessions++
            a.touch(x.startTime)
            x.swimmingLog?.let { sl ->
                a.withSwimmingLog++
                val intervals = sl.swimmingIntervals.orEmpty()
                if (intervals.isNotEmpty()) a.withSwimIntervals++
                a.swimIntervals += intervals.size
                a.swimIntervalGroups += intervals.map { it.interval }.distinct().size
                intervals.mapNotNullTo(a.strokeTypes) { it.strokeType?.name }
                if (sl.poolLength > 0) a.withPoolLength++
                sl.poolLengthUnit?.takeIf { it.isNotBlank() }?.let { a.poolLengthUnits += it }
                if (sl.totalDistance != null || sl.totalDuration != null) a.withSwimTotals++
            }
            val log = x.log.orEmpty()
            if (log.isNotEmpty()) {
                a.withLog++
                if (log.any { it.heartRate != null }) a.logFields += "heartRate"
                if (log.any { it.speed != null }) a.logFields += "speed"
                if (log.any { it.cadence != null }) a.logFields += "cadence"
                if (log.any { it.count != null }) a.logFields += "count"
                if (log.any { it.power != null }) a.logFields += "power"
            }
            if (!x.route.isNullOrEmpty()) a.withRoute++
            if (x.vo2Max != null) a.withVo2Max++
            if (x.meanHeartRate != null || x.maxHeartRate != null) a.withHeartRate++
            if (x.distance != null) a.withDistance++
            if (x.count != null) {
                a.withCount++
                x.countType?.name?.let { a.countTypes += it }
            }
            if (x.meanCadence != null) a.withCadence++
            if (x.meanPower != null) a.withPower++
            if (x.autoDetected == true) a.autoDetected++
        }

        fun sports(): List<SportEntry> = bySport.values.sortedByDescending { it.sessions }.map { it.toEntry() }
    }

    companion object {
        private const val PAGE_SIZE = 500
        private const val MAX_RECORDS = 20_000
        private const val CALL_TIMEOUT_MS = 60_000L
        private const val TYPE_TIMEOUT_MS = 180_000L
        private val FROM_DATE: LocalDate = LocalDate.of(2012, 1, 1)
        private val FROM: Instant = FROM_DATE.atStartOfDay().toInstant(ZoneOffset.UTC)

        /** Типы, на чтение которых просим разрешение (запись не запрашивается, ТЗ S-8). Профиль пользователя не читаем. */
        private val READ_TYPES: List<DataType> = listOf(
            DataTypes.EXERCISE,
            DataTypes.EXERCISE_LOCATION,
            DataTypes.SLEEP,
            DataTypes.HEART_RATE,
            DataTypes.BLOOD_OXYGEN,
            DataTypes.SKIN_TEMPERATURE,
            DataTypes.ENERGY_SCORE,
            DataTypes.STEPS,
            DataTypes.ACTIVITY_SUMMARY,
            DataTypes.FLOORS_CLIMBED,
            DataTypes.BLOOD_PRESSURE,
            DataTypes.BLOOD_GLUCOSE,
            DataTypes.BODY_COMPOSITION,
            DataTypes.BODY_TEMPERATURE,
            DataTypes.WATER_INTAKE,
            DataTypes.NUTRITION,
            DataTypes.SLEEP_APNEA,
            DataTypes.IRREGULAR_HEART_RHYTHM_NOTIFICATION,
        )
        private val READ_PERMISSIONS: Set<Permission> =
            READ_TYPES.mapTo(LinkedHashSet()) { Permission.of(it, AccessType.READ) }

        private fun errorName(code: Int?): String {
            code ?: return "no_code"
            val name = runCatching {
                ErrorCode::class.java.fields.firstOrNull {
                    Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType && it.getInt(null) == code
                }?.name
            }.getOrNull()
            return "${name ?: "code"}($code)"
        }

        private fun errorText(e: Throwable): String = when (e) {
            is HealthDataException -> "${e.javaClass.simpleName} ${errorName(e.errorCode)}"
            else -> e.javaClass.simpleName
        }

        private fun messageOf(e: Throwable): String? =
            ((e as? HealthDataException)?.errorMessage ?: e.message)?.take(160)
    }
}
