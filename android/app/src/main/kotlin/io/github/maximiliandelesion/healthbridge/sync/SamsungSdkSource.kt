package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import java.time.Instant

/**
 * Что читается из Samsung Health Data SDK (docs/PROTOCOL.md, таблица «Типы»).
 * [recordType] — `type` записей этого вида; null — ряды и суточные записи: по ним удаления и сверка не передаются.
 */
enum class SdkKind(val titleRu: String, val recordType: String?) {
    EXERCISE("Тренировки", "exercise_session"),
    SLEEP("Сон", "sleep_session"),
    HEART_RATE("Пульс", null),
    BLOOD_OXYGEN("SpO2", null),
    SKIN_TEMPERATURE("Температура кожи", null),
    ENERGY_SCORE("Energy score", null),
    STEPS("Шаги", null),
    ACTIVITY_SUMMARY("Сводка активности", null),
    FLOORS_CLIMBED("Этажи", "floors_climbed"),
    BODY_COMPOSITION("Состав тела", "body_composition"),
    WATER_INTAKE("Вода", "hydration"),
    NUTRITION("Питание", "nutrition"),
    BLOOD_PRESSURE("Давление", "blood_pressure"),
    BODY_TEMPERATURE("Температура тела", "body_temperature"),
    BLOOD_GLUCOSE("Глюкоза", "blood_glucose"),
}

/**
 * Итог чтения типа. [complete] — тип прочитан по времени целиком с [windowFrom] (без ошибок разбора и упора
 * в лимит): только тогда можно отправлять сверку (`present`).
 */
data class SdkRead(val points: Int, val complete: Boolean = false, val windowFrom: Instant? = null)

/** Источник Samsung Health Data SDK. В сборке без AAR — заглушка (included = false). Только чтение. */
interface SamsungSdkSource {
    val included: Boolean

    /** Типы с выданным разрешением на чтение. Бросает исключение, если SDK не подключается. */
    suspend fun grantedKinds(): Set<SdkKind>

    /**
     * Читает тип в [out]. [changesSince] = null — полное чтение с [from]; иначе изменения с этого момента
     * (readChanges; суточные агрегаты — перечитать последние дни). Удаления из readChanges — в [Collected.deleted].
     */
    suspend fun read(kind: SdkKind, from: Instant, changesSince: Instant?, out: Collected): SdkRead

    companion object {
        fun create(context: Context): SamsungSdkSource = SamsungSdkSourceImpl(context)
    }
}
