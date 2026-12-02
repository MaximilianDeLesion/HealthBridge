package io.github.maximiliandelesion.healthbridge.catalog

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import io.github.maximiliandelesion.healthbridge.report.ReportFormatter
import io.github.maximiliandelesion.healthbridge.report.TypeEntry
import io.github.maximiliandelesion.healthbridge.report.TypeStatus
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

/**
 * Строит каталог: по каждому типу — поддерживается ли, выдано ли разрешение, число записей, период.
 * Значения записей не читаются в отчёт: берутся только время, dataOrigin и структурные признаки.
 */
class CatalogScanner(private val client: HealthConnectClient) {

    fun isFeatureAvailable(feature: Int): Boolean =
        runCatching {
            client.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)

    fun supportedTypes(): List<HcType> = HcTypes.all.filter { it.feature == null || isFeatureAvailable(it.feature) }

    fun readPermission(type: HcType): String = HealthPermission.getReadPermission(type.recordClass)

    /** Все разрешения, которые запрашивает этап 0: чтение каждого поддерживаемого типа + фон + история. */
    fun permissionsToRequest(): Set<String> = buildSet {
        supportedTypes().forEach { add(readPermission(it)) }
        if (isFeatureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)) {
            add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        }
        if (isFeatureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)) {
            add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
        }
    }

    suspend fun grantedPermissions(): Set<String> = client.permissionController.getGrantedPermissions()

    suspend fun scan(onProgress: (done: Int, total: Int, current: HcType?) -> Unit): List<TypeEntry> {
        val granted = grantedPermissions()
        val types = HcTypes.all
        return types.mapIndexed { index, type ->
            onProgress(index, types.size, type)
            scanType(type, granted)
        }.also { onProgress(types.size, types.size, null) }
    }

    private suspend fun scanType(type: HcType, granted: Set<String>): TypeEntry {
        val base = TypeEntry(
            id = type.id,
            title = type.title,
            category = type.category,
            expected = type.expected,
            status = TypeStatus.NOT_SUPPORTED,
        )
        if (type.feature != null && !isFeatureAvailable(type.feature)) return base
        if (readPermission(type) !in granted) {
            return base.copy(status = TypeStatus.NO_PERMISSION, permissionGranted = false)
        }
        return try {
            val c = try {
                count(type)
            } catch (e: IllegalArgumentException) {
                // Часть записей шагов Health Connect не может разобрать (её пишет встроенный трекер телефона):
                // тогда считаем дни с шагами по суточным агрегатам — они записи не разбирают.
                if (type.recordClass == StepsRecord::class) countStepsByDay() else throw e
            }
            base.copy(
                status = if (c.records > 0) TypeStatus.HAS_DATA else TypeStatus.NO_DATA,
                permissionGranted = true,
                records = c.records,
                firstDate = c.first?.let(ReportFormatter::utcDate),
                lastDate = c.last?.let(ReportFormatter::utcDate),
                truncated = c.truncated,
                origins = c.origins.entries.sortedByDescending { it.value }.take(MAX_ORIGINS)
                    .associate { it.key.ifBlank { "unknown" } to it.value },
                details = c.details.toSortedMap(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Только класс исключения: сообщение теоретически может содержать данные.
            base.copy(status = TypeStatus.ERROR, permissionGranted = true, error = e.javaClass.simpleName)
        }
    }

    private class Counts {
        var records = 0L
        var first: Instant? = null
        var last: Instant? = null
        var truncated = false
        val origins = HashMap<String, Long>()
        val details = HashMap<String, Long>()
    }

    private suspend fun count(type: HcType): Counts {
        @Suppress("UNCHECKED_CAST")
        val cls = type.recordClass as KClass<Record>
        val filter = TimeRangeFilter.between(RANGE_START, Instant.now().plus(1, ChronoUnit.DAYS))
        val c = Counts()
        var token: String? = null
        var pages = 0
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    recordType = cls,
                    timeRangeFilter = filter,
                    pageSize = PAGE_SIZE,
                    pageToken = token,
                )
            )
            for (r in response.records) {
                c.records++
                val t = type.time(r)
                val first = c.first
                val last = c.last
                if (first == null || t < first) c.first = t
                if (last == null || t > last) c.last = t
                c.origins.merge(r.metadata.dataOrigin.packageName, 1L, Long::plus)
                type.details(r).forEach { c.details.merge(it, 1L, Long::plus) }
            }
            token = response.pageToken?.takeIf { it.isNotEmpty() }
            pages++
            if (token != null && pages >= MAX_PAGES) {
                c.truncated = true
                break
            }
        } while (token != null)
        return c
    }

    /** Шаги по дням через агрегаты: records = число дней с шагами, источники — по дням. */
    private suspend fun countStepsByDay(): Counts {
        val c = Counts()
        val end = LocalDateTime.now().plusDays(1)
        var from = LocalDate.of(2012, 1, 1).atStartOfDay()
        while (from < end) {
            val to = minOf(from.plusYears(1), end)
            val groups = client.aggregateGroupByPeriod(
                AggregateGroupByPeriodRequest(setOf(StepsRecord.COUNT_TOTAL), TimeRangeFilter.between(from, to), Period.ofDays(1))
            )
            for (g in groups) {
                if ((g.result[StepsRecord.COUNT_TOTAL] ?: 0L) <= 0L) continue
                c.records++
                val t = g.startTime.toInstant(ZoneOffset.UTC)
                val first = c.first
                val last = c.last
                if (first == null || t < first) c.first = t
                if (last == null || t > last) c.last = t
                g.result.dataOrigins.forEach { c.origins.merge(it.packageName, 1L, Long::plus) }
            }
            from = to
        }
        c.details["aggregatedDays"] = c.records
        c.details["recordsUnreadable"] = 1
        return c
    }

    companion object {
        private val RANGE_START: Instant = Instant.parse("2000-01-01T00:00:00Z")
        private const val PAGE_SIZE = 5000
        /** Предохранитель: не больше 1 млн записей на тип. */
        private const val MAX_PAGES = 200
        private const val MAX_ORIGINS = 5
    }
}
