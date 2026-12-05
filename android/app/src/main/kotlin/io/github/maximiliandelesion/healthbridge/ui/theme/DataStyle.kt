package io.github.maximiliandelesion.healthbridge.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.maximiliandelesion.healthbridge.report.Category

/** Цвет и значок типа данных (одинаковые в светлой и тёмной теме). */
data class DataStyle(val icon: ImageVector, val color: Color)

object DataStyles {
    val workout get() = DataStyle(Sym.DirectionsRun, Color(0xFFF06A1D))
    val sleep get() = DataStyle(Sym.Bedtime, Color(0xFF6A55E8))
    val heart get() = DataStyle(Sym.Favorite, Color(0xFFE5384F))
    val spo2 get() = DataStyle(Sym.Spo2, Color(0xFF1495B8))
    val steps get() = DataStyle(Sym.Footprint, Color(0xFF16A05A))
    val activity get() = DataStyle(Sym.LocalFireDepartment, Color(0xFFD2501C))
    val energy get() = DataStyle(Sym.Bolt, Color(0xFFB38600))
    val watch get() = DataStyle(Sym.Watch, Color(0xFF12804A))
    val temperature get() = DataStyle(Sym.Thermometer, Color(0xFFE08600))
    val body get() = DataStyle(Sym.AccessibilityNew, Color(0xFF9150D8))
    val water get() = DataStyle(Sym.WaterDrop, Color(0xFF2B7FF0))
    val nutrition get() = DataStyle(Sym.Restaurant, Color(0xFFCF3F86))
    val pressure get() = DataStyle(Sym.BloodPressure, Color(0xFFB0283F))
    val glucose get() = DataStyle(Sym.Glucose, Color(0xFFB0283F))
    val floors get() = DataStyle(Sym.Stairs, Color(0xFF16A05A))
    val other get() = DataStyle(Sym.Dataset, Color(0xFF5C5F69))

    /**
     * По ключу типа синхронизации: `sdk.EXERCISE` (Samsung Health Data SDK) или `hc.HeartRate` (Health Connect).
     */
    fun forKey(key: String): DataStyle {
        val k = key.substringAfter('.')
        return when (k) {
            "EXERCISE" -> workout
            "SLEEP" -> sleep
            "HEART_RATE" -> heart
            "BLOOD_OXYGEN" -> spo2
            "SKIN_TEMPERATURE", "BODY_TEMPERATURE" -> temperature
            "ENERGY_SCORE" -> energy
            "STEPS" -> steps
            "ACTIVITY_SUMMARY" -> activity
            "FLOORS_CLIMBED" -> floors
            "BODY_COMPOSITION" -> body
            "WATER_INTAKE" -> water
            "NUTRITION" -> nutrition
            "BLOOD_PRESSURE" -> pressure
            "BLOOD_GLUCOSE" -> glucose
            "WATCH_BATTERY" -> watch
            else -> forHcId(k)
        }
    }

    /** По имени типа Health Connect без суффикса Record. */
    fun forHcId(id: String): DataStyle = when {
        id.startsWith("Exercise") || id == "Speed" || id == "Power" || id == "CyclingPedalingCadence" -> workout
        id.startsWith("Sleep") -> sleep
        id == "OxygenSaturation" -> spo2
        id.contains("HeartRate") -> heart
        id == "Steps" || id == "StepsCadence" || id == "Distance" -> steps
        id == "FloorsClimbed" || id == "ElevationGained" -> floors
        id.contains("Calories") || id == "Vo2Max" -> activity
        id.contains("Temperature") -> temperature
        id == "Hydration" -> water
        id == "Nutrition" -> nutrition
        id == "BloodPressure" -> pressure
        id == "BloodGlucose" -> glucose
        id in setOf("Weight", "Height", "BodyFat", "LeanBodyMass", "BoneMass", "BodyWaterMass", "BasalMetabolicRate") -> body
        else -> other
    }

    fun forCategory(c: Category): DataStyle = when (c) {
        Category.WORKOUTS -> workout
        Category.HEART -> heart
        Category.SLEEP -> sleep
        Category.ACTIVITY -> steps
        Category.BODY -> body
        Category.NUTRITION -> nutrition
        Category.OTHER -> other
    }
}
