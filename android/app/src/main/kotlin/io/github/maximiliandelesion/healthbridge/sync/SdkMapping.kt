package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Перевод данных Samsung Health Data SDK в общий формат (ТЗ A-6, docs/PROTOCOL.md, «Источник samsung_sdk»).
 * Здесь нет классов SDK: сборка с SDK переводит его объекты в эти простые классы, поэтому преобразование
 * проверяется юнит-тестами и в CI, где SDK нет.
 */
object SdkMapping {
    const val SOURCE = "samsung_sdk"

    /** Общие сведения точки SDK. */
    data class Meta(val uid: String, val appId: String? = null, val device: String? = null, val offset: ZoneOffset? = null)

    /** id сессии внутри точки: первая — uid, следующие — uid#2, uid#3… */
    fun sessionId(uid: String, index: Int): String = if (index == 0) uid else "$uid#${index + 1}"

    fun sport(enumName: String?): String? = enumName?.takeIf { it.isNotBlank() && it != "UNDEFINED" }?.lowercase()

    fun stroke(enumName: String?): String? = when (enumName) {
        "FREESTYLE" -> "freestyle"
        "BREASTSTROKE" -> "breaststroke"
        "BACKSTROKE" -> "backstroke"
        "BUTTERFLY" -> "butterfly"
        "KICK_BOARD" -> "kickboard"
        "MIXED" -> "mixed"
        else -> null
    }

    fun sleepStage(enumName: String?): String? = when (enumName) {
        "AWAKE" -> "awake"
        "LIGHT" -> "light"
        "DEEP" -> "deep"
        "REM" -> "rem"
        else -> null
    }

    fun poolLengthM(length: Int, unit: String?): Double =
        if (unit?.trim()?.lowercase()?.startsWith("y") == true) roundTo(length * 0.9144, 2) else length.toDouble()

    private fun secs(d: Duration?): Double? = d?.let { it.toMillis() / 1000.0 }

    data class SwimLength(val duration: Duration?, val strokes: Int?, val interval: Int?, val stroke: String?)

    data class Swim(
        val poolLength: Int,
        val poolLengthUnit: String?,
        val totalDistanceM: Float?,
        val totalDuration: Duration?,
        val lengths: List<SwimLength>,
    )

    data class Exercise(
        val meta: Meta,
        val index: Int = 0,
        val sport: String?,
        val title: String? = null,
        val start: Instant,
        val end: Instant?,
        val duration: Duration? = null,
        val distanceM: Float? = null,
        val energyKcal: Float? = null,
        val meanHr: Float? = null,
        val maxHr: Float? = null,
        val minHr: Float? = null,
        val meanSpeed: Float? = null,
        val maxSpeed: Float? = null,
        val meanCadence: Float? = null,
        val maxCadence: Float? = null,
        val meanPower: Float? = null,
        val maxPower: Float? = null,
        val altitudeGain: Float? = null,
        val altitudeLoss: Float? = null,
        val count: Int? = null,
        val countType: String? = null,
        val vo2max: Float? = null,
        val autoDetected: Boolean? = null,
        val swim: Swim? = null,
        /** Журнал тренировки: пульс по времени. */
        val heartRateLog: List<Pair<Instant, Float>> = emptyList(),
    )

    fun swimValues(s: Swim): Pair<JsonObject, List<JsonObject>> {
        val poolM = poolLengthM(s.poolLength, s.poolLengthUnit)
        val swim = values {
            if (s.poolLength > 0) {
                num("pool_length", s.poolLength)
                str("pool_length_unit", s.poolLengthUnit?.trim()?.lowercase())
                num("pool_length_m", poolM)
            }
            num("distance_m", s.totalDistanceM)
            num("duration_s", secs(s.totalDuration))
            num("lengths", s.lengths.size)
        }
        val laps = s.lengths.mapIndexed { i, l ->
            values {
                num("index", i + 1)
                num("interval", l.interval)
                num("duration_s", secs(l.duration))
                num("strokes", l.strokes)
                str("stroke", stroke(l.stroke))
                if (s.poolLength > 0) num("distance_m", poolM)
            }
        }
        return swim to laps
    }

    fun exercise(e: Exercise, out: Collected) {
        val id = sessionId(e.meta.uid, e.index)
        val v = values {
            str("sport", sport(e.sport))
            str("title", e.title)
            num("duration_s", secs(e.duration) ?: e.end?.let { (it.toEpochMilli() - e.start.toEpochMilli()) / 1000.0 })
            num("distance_m", e.distanceM?.takeIf { it > 0f })
            num("energy_kcal", e.energyKcal)
            num("avg_hr_bpm", e.meanHr)
            num("max_hr_bpm", e.maxHr)
            num("min_hr_bpm", e.minHr)
            num("avg_speed_m_s", e.meanSpeed)
            num("max_speed_m_s", e.maxSpeed)
            num("avg_cadence_per_min", e.meanCadence)
            num("max_cadence_per_min", e.maxCadence)
            num("avg_power_w", e.meanPower)
            num("max_power_w", e.maxPower)
            num("altitude_gain_m", e.altitudeGain)
            num("altitude_loss_m", e.altitudeLoss)
            num("count", e.count)
            str("count_type", e.countType?.lowercase())
            num("vo2max_ml_kg_min", e.vo2max)
            bool("auto_detected", e.autoDetected)
            e.swim?.let { s ->
                val (swim, laps) = swimValues(s)
                obj("swim", swim)
                if (laps.isNotEmpty()) arr("laps", laps)
            }
        }
        out.add(record(e.meta, "exercise_session", id, e.start, e.end, v))
        for ((t, hr) in e.heartRateLog) {
            if (hr > 0f) out.point("exercise_heart_rate", SOURCE, id, "bpm", Iso.of(t, e.meta.offset), hr)
        }
    }

    data class Stage(val start: Instant, val end: Instant, val stage: String?)

    data class Sleep(
        val meta: Meta,
        val index: Int = 0,
        val start: Instant,
        val end: Instant,
        val duration: Duration? = null,
        val stages: List<Stage> = emptyList(),
        val score: Int? = null,
    )

    fun sleep(s: Sleep): OutRecord {
        val byStage = HashMap<String, Double>()
        val stages = s.stages.sortedBy { it.start }.mapNotNull { st ->
            val name = sleepStage(st.stage) ?: return@mapNotNull null
            byStage.merge(name, (st.end.toEpochMilli() - st.start.toEpochMilli()) / 1000.0, Double::plus)
            values {
                str("start", Iso.of(st.start, s.meta.offset))
                str("end", Iso.of(st.end, s.meta.offset))
                str("stage", name)
            }
        }
        val v = values {
            num("duration_s", secs(s.duration) ?: ((s.end.toEpochMilli() - s.start.toEpochMilli()) / 1000.0))
            for (name in listOf("awake", "light", "deep", "rem")) num("${name}_s", byStage[name])
            num("sleep_score", s.score)
            if (stages.isNotEmpty()) arr("stages", stages)
        }
        return record(s.meta, "sleep_session", sessionId(s.meta.uid, s.index), s.start, s.end, v)
    }

    fun record(meta: Meta, type: String, id: String, start: Instant, end: Instant?, values: JsonObject) = OutRecord(
        source = SOURCE,
        type = type,
        id = id,
        start = Iso.of(start, meta.offset),
        end = end?.takeIf { it >= start }?.let { Iso.of(it, meta.offset) },
        values = values,
        device = meta.device,
        originApp = meta.appId,
    )

    fun record(meta: Meta, type: String, start: Instant, end: Instant?, values: JsonObject) =
        record(meta, type, meta.uid, start, end, values)

    /** Запись за местный день (агрегаты, Energy score): id daily:ГГГГ-ММ-ДД. */
    fun daily(type: String, day: LocalDate, zone: ZoneId, values: JsonObject, withEnd: Boolean = true): OutRecord {
        val start = day.atStartOfDay(zone).toOffsetDateTime()
        val end = day.plusDays(1).atStartOfDay(zone).toOffsetDateTime()
        return OutRecord(
            source = SOURCE,
            type = type,
            id = "daily:$day",
            start = Iso.of(start.toInstant(), start.offset),
            end = if (withEnd) Iso.of(end.toInstant(), end.offset) else null,
            values = values,
        )
    }

    /** Ряд SDK (пульс, SpO2, температура кожи): точка на элемент; без ряда — одна точка значения точки SDK. */
    fun seriesPoints(
        type: String, unit: String, meta: Meta, pointStart: Instant, single: Float?,
        samples: List<Pair<Instant, Float>>, out: Collected,
    ) {
        if (samples.isNotEmpty()) {
            for ((t, v) in samples) if (v > 0f) out.point(type, SOURCE, null, unit, Iso.of(t, meta.offset), v)
        } else if (single != null && single > 0f) {
            out.point(type, SOURCE, null, unit, Iso.of(pointStart, meta.offset), single)
        }
    }
}
