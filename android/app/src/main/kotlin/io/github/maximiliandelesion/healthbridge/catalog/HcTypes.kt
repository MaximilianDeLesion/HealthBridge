package io.github.maximiliandelesion.healthbridge.catalog

import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.ExerciseRouteResult
import io.github.maximiliandelesion.healthbridge.report.Category
import io.github.maximiliandelesion.healthbridge.report.Category.*
import java.time.Instant
import kotlin.reflect.KClass

/**
 * Тип Health Connect, который проверяет каталог.
 * [time] — момент записи (для периода); [details] — структурные признаки записи без значений.
 */
class HcType(
    val id: String,
    val title: String,
    val category: Category,
    val recordClass: KClass<out Record>,
    val expected: Boolean,
    /** HealthConnectFeatures.FEATURE_*, без которой тип недоступен; null — тип есть всегда. */
    val feature: Int?,
    val time: (Record) -> Instant,
    val details: (Record) -> List<String>,
)

private inline fun <reified T : Record> t(
    id: String,
    title: String,
    category: Category,
    expected: Boolean = false,
    feature: Int? = null,
    noinline details: (T) -> List<String> = { emptyList() },
    noinline time: (T) -> Instant,
): HcType = HcType(
    id = id,
    title = title,
    category = category,
    recordClass = T::class,
    expected = expected,
    feature = feature,
    time = { time(it as T) },
    details = { details(it as T) },
)

/**
 * Типы Health Connect, которые может отдать Samsung Health (ТЗ A-1) и смежные с ними.
 * expected = true — тип из ожидаемого списка A-1. Итоговый список фиксируется по отчёту этапа 0.
 * Сознательно не запрашиваются: сексуальная активность, тесты на овуляцию, цервикальная слизь,
 * межменструальные кровотечения, медицинские записи (PHR) — Samsung Health их не пишет или они избыточно чувствительны.
 */
@OptIn(ExperimentalMindfulnessSessionApi::class)
object HcTypes {
    val all: List<HcType> = listOf(
        // Тренировки
        t<ExerciseSessionRecord>(
            "ExerciseSession", "Тренировки", WORKOUTS, expected = true,
            details = { r ->
                buildList {
                    if (r.laps.isNotEmpty()) add("withLaps")
                    if (r.segments.isNotEmpty()) add("withSegments")
                    if (r.exerciseRouteResult !is ExerciseRouteResult.NoData) add("withRoute")
                }
            },
        ) { it.startTime },
        t<PlannedExerciseSessionRecord>(
            "PlannedExerciseSession", "Запланированные тренировки", WORKOUTS,
            feature = HealthConnectFeatures.FEATURE_PLANNED_EXERCISE,
        ) { it.startTime },
        t<SpeedRecord>("Speed", "Скорость", WORKOUTS) { it.startTime },
        t<PowerRecord>("Power", "Мощность", WORKOUTS) { it.startTime },
        t<CyclingPedalingCadenceRecord>("CyclingPedalingCadence", "Каденс педалирования", WORKOUTS) { it.startTime },
        t<StepsCadenceRecord>("StepsCadence", "Каденс шагов", WORKOUTS) { it.startTime },

        // Пульс
        t<HeartRateRecord>("HeartRate", "Пульс", HEART, expected = true) { it.startTime },
        t<RestingHeartRateRecord>("RestingHeartRate", "Пульс покоя", HEART, expected = true) { it.time },
        t<HeartRateVariabilityRmssdRecord>(
            "HeartRateVariabilityRmssd", "Вариабельность пульса (RMSSD)", HEART, expected = true,
        ) { it.time },

        // Сон
        t<SleepSessionRecord>(
            "SleepSession", "Сон", SLEEP, expected = true,
            details = { r -> if (r.stages.isNotEmpty()) listOf("withStages") else emptyList() },
        ) { it.startTime },

        // Активность
        t<StepsRecord>("Steps", "Шаги", ACTIVITY, expected = true) { it.startTime },
        t<DistanceRecord>("Distance", "Дистанция", ACTIVITY, expected = true) { it.startTime },
        t<FloorsClimbedRecord>("FloorsClimbed", "Этажи", ACTIVITY, expected = true) { it.startTime },
        t<ElevationGainedRecord>("ElevationGained", "Набор высоты", ACTIVITY) { it.startTime },
        t<ActiveCaloriesBurnedRecord>("ActiveCaloriesBurned", "Активные калории", ACTIVITY, expected = true) { it.startTime },
        t<TotalCaloriesBurnedRecord>("TotalCaloriesBurned", "Всего калорий", ACTIVITY, expected = true) { it.startTime },
        t<Vo2MaxRecord>("Vo2Max", "VO2max", ACTIVITY, expected = true) { it.time },
        t<WheelchairPushesRecord>("WheelchairPushes", "Толчки коляски", ACTIVITY) { it.startTime },

        // Тело
        t<WeightRecord>("Weight", "Вес", BODY, expected = true) { it.time },
        t<HeightRecord>("Height", "Рост", BODY) { it.time },
        t<BodyFatRecord>("BodyFat", "Жир, %", BODY, expected = true) { it.time },
        t<LeanBodyMassRecord>("LeanBodyMass", "Безжировая масса", BODY, expected = true) { it.time },
        t<BodyWaterMassRecord>("BodyWaterMass", "Вода в теле", BODY, expected = true) { it.time },
        t<BoneMassRecord>("BoneMass", "Костная масса", BODY, expected = true) { it.time },
        t<BasalMetabolicRateRecord>("BasalMetabolicRate", "Базовый обмен", BODY, expected = true) { it.time },
        t<BodyTemperatureRecord>("BodyTemperature", "Температура тела", BODY, expected = true) { it.time },
        t<BasalBodyTemperatureRecord>("BasalBodyTemperature", "Базальная температура", BODY) { it.time },
        t<SkinTemperatureRecord>(
            "SkinTemperature", "Температура кожи", BODY,
            feature = HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
        ) { it.startTime },

        // Питание
        t<NutritionRecord>("Nutrition", "Питание", NUTRITION, expected = true) { it.startTime },
        t<HydrationRecord>("Hydration", "Вода", NUTRITION, expected = true) { it.startTime },

        // Прочее
        t<OxygenSaturationRecord>("OxygenSaturation", "Насыщение кислородом", OTHER, expected = true) { it.time },
        t<BloodPressureRecord>("BloodPressure", "Давление", OTHER, expected = true) { it.time },
        t<BloodGlucoseRecord>("BloodGlucose", "Глюкоза", OTHER, expected = true) { it.time },
        t<RespiratoryRateRecord>("RespiratoryRate", "Частота дыхания", OTHER, expected = true) { it.time },
        t<MindfulnessSessionRecord>(
            "MindfulnessSession", "Медитации", OTHER,
            feature = HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        ) { it.startTime },
        t<MenstruationPeriodRecord>("MenstruationPeriod", "Менструальный цикл: периоды", OTHER) { it.startTime },
        t<MenstruationFlowRecord>("MenstruationFlow", "Менструальный цикл: интенсивность", OTHER) { it.time },
    )
}
