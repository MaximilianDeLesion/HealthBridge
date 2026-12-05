package io.github.maximiliandelesion.healthbridge.wear

/** Заряд часов в момент чтения. [charging] — часы на зарядке (подключено питание, в т. ч. беспроводное). */
data class BatteryReading(val level: Int, val charging: Boolean, val atMs: Long)

/** Почему заряд уходит на телефон (поле `reason` в Data Layer, docs/WATCH.md). */
enum class SendReason(val code: String, val titleRu: String) {
    FIRST("first", "первая отправка"),
    MANUAL("manual", "вручную"),
    CHARGER("charger", "зарядка подключена или отключена"),
    CHANGE("change", "заряд изменился на 5 % и больше"),
    THRESHOLD("threshold", "заряд перешёл порог"),
    HEARTBEAT("heartbeat", "контрольная отправка"),
}

/**
 * Когда слать заряд на телефон (S8). Каждая отправка будит Bluetooth, поэтому шлём только то, что телефону нужно:
 * изменение на [STEP] % и больше от последнего отправленного, переход порога предупреждения (заряд стал ниже
 * порога или снова не ниже), подключение или отключение зарядки. Раз в [HEARTBEAT_MS] — контрольная отправка, чтобы
 * телефон видел, что часы на связи. «Ниже порога» — `level < threshold`, как на телефоне.
 */
object SendPolicy {
    const val STEP = 5
    const val HEARTBEAT_MS = 2L * 60 * 60 * 1000
    const val DEFAULT_THRESHOLD = 20

    fun decide(last: BatteryReading?, now: BatteryReading, threshold: Int, force: Boolean = false): SendReason? = when {
        force -> SendReason.MANUAL
        last == null -> SendReason.FIRST
        now.charging != last.charging -> SendReason.CHARGER
        kotlin.math.abs(now.level - last.level) >= STEP -> SendReason.CHANGE
        (last.level < threshold) != (now.level < threshold) -> SendReason.THRESHOLD
        now.atMs - last.atMs >= HEARTBEAT_MS || now.atMs < last.atMs -> SendReason.HEARTBEAT
        else -> null
    }
}
