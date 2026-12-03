package io.github.maximiliandelesion.healthbridge.sync

import java.time.Duration
import java.time.Instant

/**
 * Нарастающая пауза между попытками по расписанию (ТЗ A-16, docs/PROTOCOL.md «Очередь и повторы»):
 * после K неудачных попыток подряд следующая — не раньше чем через 15 мин × 2^(K−1), но не больше 60 мин.
 * Событие Wi-Fi, служба и кнопки на экране пробуют сразу. Удачная попытка сбрасывает счёт.
 */
object RetryPolicy {
    val BASE: Duration = Duration.ofMinutes(15)
    val MAX: Duration = Duration.ofMinutes(60)
    const val DEFAULT_ATTEMPTS = 3
    const val MAX_ATTEMPTS = 10

    fun pauseAfter(failures: Int): Duration {
        if (failures <= 0) return Duration.ZERO
        val shift = (failures - 1).coerceAtMost(10)
        val p = BASE.multipliedBy(1L shl shift)
        return if (p > MAX) MAX else p
    }

    /** Когда можно пробовать по расписанию; null — сейчас. */
    fun nextAt(failures: Int, lastFailAt: Instant?): Instant? =
        if (failures <= 0 || lastFailAt == null) null else lastFailAt.plus(pauseAfter(failures))

    /**
     * Пора ли попытке по расписанию. Запас 1 мин: WorkManager запускает периодическую работу не точно в срок,
     * без запаса пауза 15 мин превращалась бы в 30.
     */
    fun due(failures: Int, lastFailAt: Instant?, now: Instant): Boolean {
        val at = nextAt(failures, lastFailAt) ?: return true
        return !now.plus(Duration.ofMinutes(1)).isBefore(at)
    }
}
