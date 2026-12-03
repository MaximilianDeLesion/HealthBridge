package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.round

/** Модель пакета docs/PROTOCOL.md (POST /v1/records). */
@Serializable
data class OutRecord(
    val source: String,
    val type: String,
    val id: String,
    val start: String,
    val end: String? = null,
    val values: JsonObject = JsonObject(emptyMap()),
    val device: String? = null,
    @SerialName("origin_app") val originApp: String? = null,
)

@Serializable
data class OutSeries(
    val type: String,
    val source: String,
    val ref: String? = null,
    val unit: String? = null,
    val points: List<JsonArray>,
)

/** Удаление в источнике (docs/PROTOCOL.md, «Удаления и сверка»): ключ source + type + id. */
@Serializable
data class DeletedItem(val source: String, val type: String, val id: String)

/** Сверка: полный список id записей типа со start в окне [from, to). */
@Serializable
data class PresentItem(val source: String, val type: String, val from: String, val to: String, val ids: List<String>)

@Serializable
data class OutBatch(
    @SerialName("batch_id") val batchId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("sent_at") val sentAt: String,
    val records: List<OutRecord> = emptyList(),
    val series: List<OutSeries> = emptyList(),
    val deleted: List<DeletedItem> = emptyList(),
    val present: List<PresentItem> = emptyList(),
)

@Serializable
data class BatchErrorItem(val index: Int = 0, val key: String? = null, val code: String? = null, val message: String? = null)

@Serializable
data class BatchResult(
    @SerialName("batch_id") val batchId: String = "",
    val accepted: Int = 0,
    val duplicates: Int = 0,
    val rejected: Int = 0,
    /** null — приёмник не знает про удаления (старая версия): поле отсутствует в ответе. */
    val deleted: Int? = null,
    @SerialName("deleted_unknown") val deletedUnknown: Int = 0,
    val present: Int = 0,
    @SerialName("present_refused") val presentRefused: Int = 0,
    @SerialName("by_type") val byType: Map<String, TypeCounts> = emptyMap(),
    val errors: List<BatchErrorItem> = emptyList(),
    /** Ответ POST /v1/dry-run: ничего не сохранено. */
    @SerialName("dry_run") val dryRun: Boolean = false,
)

@Serializable
data class TypeCounts(val accepted: Int = 0, val duplicates: Int = 0, val rejected: Int = 0)

/** GET /v1/status (docs/PROTOCOL.md). Поля S5 необязательные: у старого приёмника нет [version]. */
@Serializable
data class PcStatus(
    val receiver: String = "",
    val version: String? = null,
    val proto: Int? = null,
    val name: String? = null,
    @SerialName("last_receive_at") val lastReceiveAt: String? = null,
    @SerialName("last_mcp_call_at") val lastMcpCallAt: String? = null,
    val counts: Map<String, Long> = emptyMap(),
    @SerialName("db_records") val dbRecords: Long = 0,
    val db: PcDb? = null,
    val mcp: PcMcp? = null,
    @SerialName("last_batch") val lastBatch: PcLastBatch? = null,
    @SerialName("problems_24h") val problems24h: Int = 0,
    @SerialName("last_problem") val lastProblem: PcProblem? = null,
)

@Serializable
data class PcDb(val ok: Boolean = true, val error: String? = null, @SerialName("size_bytes") val sizeBytes: Long? = null)

@Serializable
data class PcMcp(val installed: Boolean? = null, @SerialName("last_call_at") val lastCallAt: String? = null, @SerialName("last_tool") val lastTool: String? = null)

@Serializable
data class PcLastBatch(
    @SerialName("batch_id") val batchId: String = "",
    val at: String? = null,
    val accepted: Int = 0,
    val duplicates: Int = 0,
    val rejected: Int = 0,
)

@Serializable
data class PcProblem(val at: String? = null, val step: String? = null, val level: String? = null, val code: String? = null, val message: String? = null)

@Serializable
data class HelloResponse(
    val proto: Int = 0,
    val server: String = "",
    val version: String = "",
    val name: String = "",
    val paired: Boolean = false,
    /** Необязательные возможности приёмника (docs/PROTOCOL.md, GET /v1/hello): deleted, present, dry_run. */
    val features: List<String> = emptyList(),
    /** `server` — приёмник на VPS, `pc` или нет поля — на ПК (docs/PROTOCOL.md «Сервер на VPS»). */
    val mode: String? = null,
)

@Serializable
data class PairRequest(
    @SerialName("pair_key") val pairKey: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
)

@Serializable
data class PairResponse(@SerialName("device_token") val deviceToken: String, @SerialName("device_id") val deviceId: String = "")

@Serializable
data class ErrorResponse(val error: String = "", val message: String = "")

val ProtocolJson = Json {
    explicitNulls = false
    encodeDefaults = true
    ignoreUnknownKeys = true
}

/** Время по протоколу: ISO 8601 со смещением, точность — миллисекунды. */
object Iso {
    private val fmt: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun of(t: Instant, offset: ZoneOffset? = null): String {
        val ms = t.truncatedTo(ChronoUnit.MILLIS)
        val off = offset ?: ZoneId.systemDefault().rules.getOffset(ms)
        return OffsetDateTime.ofInstant(ms, off).format(fmt)
    }
}

/** Значения записи: поля с null и нечисловыми числами (NaN, ∞) не попадают в JSON. */
class ValuesBuilder {
    private val m = LinkedHashMap<String, JsonElement>()

    fun num(key: String, v: Number?, digits: Int = 3) {
        when (v) {
            null -> return
            is Int, is Long, is Short, is Byte -> m[key] = JsonPrimitive(v)
            else -> {
                val d = v.toDouble()
                if (!d.isFinite()) return
                m[key] = JsonPrimitive(roundTo(d, digits))
            }
        }
    }

    fun str(key: String, v: String?) {
        if (!v.isNullOrEmpty()) m[key] = JsonPrimitive(v)
    }

    fun bool(key: String, v: Boolean?) {
        if (v != null) m[key] = JsonPrimitive(v)
    }

    fun obj(key: String, v: JsonObject?) {
        if (v != null) m[key] = v
    }

    fun arr(key: String, v: List<JsonObject>?) {
        if (v != null) m[key] = JsonArray(v)
    }

    fun build(): JsonObject = JsonObject(m)
}

fun values(block: ValuesBuilder.() -> Unit): JsonObject = ValuesBuilder().apply(block).build()

fun roundTo(d: Double, digits: Int): Double {
    var f = 1.0
    repeat(digits) { f *= 10 }
    return round(d * f) / f
}

fun point(t: String, v: Number): JsonArray = JsonArray(listOf(JsonPrimitive(t), JsonPrimitive(if (v is Float || v is Double) roundTo(v.toDouble(), 3) else v)))

/** Собранные к отправке записи и точки рядов одного типа данных. */
class Collected {
    val records = ArrayList<OutRecord>()
    val deleted = ArrayList<DeletedItem>()
    val present = ArrayList<PresentItem>()
    private val series = LinkedHashMap<List<String?>, MutableList<JsonArray>>()

    fun add(r: OutRecord) {
        records += r
    }

    fun point(type: String, source: String, ref: String?, unit: String?, t: String, v: Number) {
        val d = v.toDouble()
        if (!d.isFinite()) return
        series.getOrPut(listOf(type, source, ref, unit)) { ArrayList() } += point(t, v)
    }

    fun series(): List<OutSeries> = series.map { (k, pts) -> OutSeries(type = k[0]!!, source = k[1]!!, ref = k[2], unit = k[3], points = pts) }

    val pointCount: Int get() = series.values.sumOf { it.size }
    val isEmpty: Boolean get() = records.isEmpty() && series.isEmpty() && deleted.isEmpty() && present.isEmpty()
}
