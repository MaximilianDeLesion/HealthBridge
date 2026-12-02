package io.github.maximiliandelesion.healthbridge.sdkprobe

import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import kotlinx.serialization.Serializable

/**
 * Отчёт пробы Samsung Health Data SDK. Чистая модель без Android-зависимостей.
 *
 * Приватность (ТЗ S-7): только типы, статусы, счётчики записей, даты (UTC, без времени),
 * имена пакетов-источников и названия полей/видов спорта/стилей. Никаких значений здоровья.
 */
@Serializable
data class SdkProbeReport(
    val reportVersion: Int = REPORT_VERSION,
    val appVersion: String,
    val generatedAtUtc: String,
    val device: DeviceInfo?,
    val samsungHealth: SamsungHealthInfo?,
    /** true — APK собран с библиотекой SDK; false — сборка без SDK (например, из CI). */
    val sdkIncluded: Boolean,
    val sdkVersion: String? = null,
    val connection: SdkConnection? = null,
    val scan: SdkScanResult? = null,
    /** Типы, которых нет в SDK этой версии (нужны были по ТЗ / отчёту каталога). */
    val notInSdk: List<String> = NOT_IN_SDK,
) {
    companion object {
        const val REPORT_VERSION = 1
        val NOT_IN_SDK = listOf(
            "stress (стресс)",
            "heart_rate_variability (HRV)",
            "resting_heart_rate (пульс покоя)",
            "vo2max как отдельный тип (есть только поле тренировки, см. withVo2Max)",
            "respiratory_rate (частота дыхания)",
        )
    }
}

@Serializable
enum class SdkConnectionStatus(val titleRu: String) {
    CONNECTED("подключено"),
    ERROR("ошибка подключения"),
    NOT_INCLUDED("SDK не включён в эту сборку"),
}

@Serializable
data class SdkConnection(
    val status: SdkConnectionStatus,
    /** Класс исключения и имя кода ошибки SDK (ErrorCode), если подключиться не удалось. */
    val error: String? = null,
    /** Текст ошибки от SDK (без данных пользователя), обрезан. */
    val errorMessage: String? = null,
    /** У ошибки есть решение (обновить/включить Samsung Health, принять условия) — кнопка «Исправить». */
    val resolvable: Boolean = false,
    /** Имена типов с выданным разрешением на чтение. */
    val granted: List<String> = emptyList(),
    /** Имена типов, на чтение которых разрешения нет. */
    val missing: List<String> = emptyList(),
)

@Serializable
enum class SdkTypeStatus(val mark: String, val titleRu: String) {
    HAS_DATA("✓", "есть данные"),
    EMPTY("○", "нет записей"),
    NO_PERMISSION("✗", "нет разрешения"),
    ERROR("!", "ошибка чтения"),
}

@Serializable
data class SdkTypeEntry(
    val id: String,
    val title: String,
    val status: SdkTypeStatus,
    /** Число записей (или дней/месяцев для агрегатов — см. unit). */
    val records: Int? = null,
    val unit: String = "зап.",
    /** true — прочитано не всё (сработал лимит), records — нижняя граница. */
    val truncated: Boolean = false,
    val firstDate: String? = null,
    val lastDate: String? = null,
    /** Счётчики и списки названий (без значений здоровья): ключ → текст. */
    val details: Map<String, String> = emptyMap(),
    /** Пакет-источник → число записей. */
    val origins: Map<String, Int> = emptyMap(),
    val error: String? = null,
)

/** Подробности тренировок одного вида спорта. Только счётчики и названия. */
@Serializable
data class SportEntry(
    val sport: String,
    val sessions: Int,
    val firstDate: String? = null,
    val lastDate: String? = null,
    val withSwimmingLog: Int = 0,
    val withSwimIntervals: Int = 0,
    /** Сумма отрезков (SwimmingInterval) по всем заплывам. */
    val swimIntervals: Int = 0,
    /** Сумма различных номеров interval по заплывам — если меньше swimIntervals, отрезки сгруппированы в серии. */
    val swimIntervalGroups: Int = 0,
    val strokeTypes: List<String> = emptyList(),
    val withPoolLength: Int = 0,
    val poolLengthUnits: List<String> = emptyList(),
    val withSwimTotals: Int = 0,
    val withLog: Int = 0,
    /** Какие поля встречаются в ExerciseLog (heartRate, speed, cadence, count, power). */
    val logFields: List<String> = emptyList(),
    val withRoute: Int = 0,
    val withVo2Max: Int = 0,
    val withHeartRate: Int = 0,
    val withDistance: Int = 0,
    val withCount: Int = 0,
    val countTypes: List<String> = emptyList(),
    val withCadence: Int = 0,
    val withPower: Int = 0,
    val autoDetected: Int = 0,
)

@Serializable
data class SdkScanResult(
    val types: List<SdkTypeEntry>,
    val sports: List<SportEntry> = emptyList(),
    /** Записей тренировок, в которых больше одного отрезка-сессии (например, триатлон). */
    val multiSessionExercises: Int = 0,
)
