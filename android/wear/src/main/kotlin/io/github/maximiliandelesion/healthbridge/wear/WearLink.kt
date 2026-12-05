package io.github.maximiliandelesion.healthbridge.wear

/**
 * Контракт часы ↔ телефон в Wearable Data Layer (docs/WATCH.md, раздел «Как это устроено»). Те же строки — в
 * android/app/.../watch/WatchLink.kt; меняешь здесь — меняй и там.
 */
object WearLink {
    /** Заряд часов: DataItem, который часы перезаписывают при каждой отправке. */
    const val PATH_BATTERY = "/hb/watch/battery"
    /** Настройки с телефона: порог предупреждения. Пишет телефон, часы читают при каждой проверке. */
    const val PATH_CONFIG = "/hb/watch/config"

    const val KEY_LEVEL = "level"
    const val KEY_CHARGING = "charging"
    const val KEY_AT = "at_ms"
    const val KEY_REASON = "reason"
    const val KEY_THRESHOLD = "threshold"
}
