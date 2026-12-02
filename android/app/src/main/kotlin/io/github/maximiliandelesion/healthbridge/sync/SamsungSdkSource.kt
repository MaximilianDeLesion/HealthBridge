package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import java.time.Instant

/** Что читается из Samsung Health Data SDK (docs/PROTOCOL.md, таблица «Типы»). */
enum class SdkKind(val titleRu: String) {
    EXERCISE("Тренировки"),
    SLEEP("Сон"),
    HEART_RATE("Пульс"),
    BLOOD_OXYGEN("SpO2"),
    SKIN_TEMPERATURE("Температура кожи"),
    ENERGY_SCORE("Energy score"),
    STEPS("Шаги"),
    ACTIVITY_SUMMARY("Сводка активности"),
    FLOORS_CLIMBED("Этажи"),
    BODY_COMPOSITION("Состав тела"),
    WATER_INTAKE("Вода"),
    NUTRITION("Питание"),
    BLOOD_PRESSURE("Давление"),
    BODY_TEMPERATURE("Температура тела"),
    BLOOD_GLUCOSE("Глюкоза"),
}

/** Источник Samsung Health Data SDK. В сборке без AAR — заглушка (included = false). Только чтение. */
interface SamsungSdkSource {
    val included: Boolean

    /** Типы с выданным разрешением на чтение. Бросает исключение, если SDK не подключается. */
    suspend fun grantedKinds(): Set<SdkKind>

    /**
     * Читает тип в [out]. [changesSince] = null — полное чтение с [from]; иначе изменения с этого момента
     * (readChanges; суточные агрегаты — перечитать последние дни). Возвращает число прочитанных точек SDK.
     */
    suspend fun read(kind: SdkKind, from: Instant, changesSince: Instant?, out: Collected): Int

    companion object {
        fun create(context: Context): SamsungSdkSource = SamsungSdkSourceImpl(context)
    }
}
