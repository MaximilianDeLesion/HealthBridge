package io.github.maximiliandelesion.healthbridge.report

import kotlinx.serialization.Serializable

/**
 * Отчёт каталога данных (этап 0). Чистая модель без Android-зависимостей.
 *
 * Приватность (ТЗ S-7): здесь только типы, статусы, счётчики, даты первой/последней записи
 * и имена пакетов-источников. Никаких значений здоровья.
 */
@Serializable
data class CatalogReport(
    val reportVersion: Int = REPORT_VERSION,
    val appVersion: String,
    val generatedAtUtc: String,
    val device: DeviceInfo,
    val healthConnect: HealthConnectInfo,
    val samsungHealth: SamsungHealthInfo,
    /** true, если каталог построен (типы прочитаны); false — только сведения об устройстве. */
    val scanned: Boolean,
    val types: List<TypeEntry> = emptyList(),
) {
    companion object {
        const val REPORT_VERSION = 1
    }
}

@Serializable
data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
)

@Serializable
enum class HcStatus(val titleRu: String) {
    AVAILABLE("доступен"),
    UPDATE_REQUIRED("нужно обновить"),
    NOT_INSTALLED("не установлен"),
}

@Serializable
data class HealthConnectInfo(
    val status: HcStatus,
    /** Найденные пакеты Health Connect: имя пакета → versionName. */
    val packages: Map<String, String> = emptyMap(),
    /** Функции Health Connect (FEATURE_*) → доступна ли на устройстве. */
    val features: Map<String, Boolean> = emptyMap(),
    /** Выдано ли разрешение «чтение в фоне»; null — функция недоступна или HC не установлен. */
    val backgroundReadGranted: Boolean? = null,
    /** Выдано ли разрешение «чтение истории старше 30 дней»; null — функция недоступна. */
    val historyReadGranted: Boolean? = null,
)

@Serializable
data class SamsungHealthInfo(
    val installed: Boolean,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val enabled: Boolean? = null,
    val dataSdkMinVersion: String = DATA_SDK_MIN_VERSION,
    /** Подходит ли версия Samsung Health для Data SDK; null — не установлен или версия не распознана. */
    val meetsDataSdkMinVersion: Boolean? = null,
    /** Проверялся ли сам Data SDK (нужен AAR Samsung; на этапе 0 — нет). */
    val dataSdkChecked: Boolean = false,
) {
    companion object {
        /** developer.samsung.com/health/data/overview.html: «requires Samsung Health version 6.30.2 or later». */
        const val DATA_SDK_MIN_VERSION = "6.30.2"
        const val DATA_SDK_MIN_ANDROID_SDK = 29
    }
}

/** Категории из ТЗ A-4. */
@Serializable
enum class Category(val titleRu: String) {
    WORKOUTS("Тренировки"),
    HEART("Пульс"),
    SLEEP("Сон"),
    ACTIVITY("Активность"),
    BODY("Тело"),
    NUTRITION("Питание"),
    OTHER("Прочее"),
}

@Serializable
enum class TypeStatus(val titleRu: String, val mark: String) {
    HAS_DATA("есть данные", "✓"),
    NO_DATA("нет записей", "○"),
    NO_PERMISSION("нет разрешения", "✗"),
    NOT_SUPPORTED("не поддерживается этой версией Health Connect", "—"),
    ERROR("ошибка чтения", "!"),
}

@Serializable
data class TypeEntry(
    /** Имя типа Health Connect без суффикса Record, например "HeartRate". */
    val id: String,
    val title: String,
    val category: Category,
    /** Тип из ожидаемого списка ТЗ A-1. */
    val expected: Boolean,
    val status: TypeStatus,
    /** Выдано ли разрешение на чтение; null — тип не поддерживается. */
    val permissionGranted: Boolean? = null,
    val records: Long? = null,
    /** Дата (UTC, yyyy-MM-dd) самой ранней записи. */
    val firstDate: String? = null,
    /** Дата (UTC, yyyy-MM-dd) самой поздней записи. */
    val lastDate: String? = null,
    /** Подсчёт остановлен на лимите страниц — записей не меньше, чем [records]. */
    val truncated: Boolean = false,
    /** Пакет-источник (dataOrigin) → число записей. */
    val origins: Map<String, Long> = emptyMap(),
    /** Структурные признаки без значений: например, withLaps → число тренировок с кругами. */
    val details: Map<String, Long> = emptyMap(),
    /** Класс исключения при ошибке чтения. */
    val error: String? = null,
)
