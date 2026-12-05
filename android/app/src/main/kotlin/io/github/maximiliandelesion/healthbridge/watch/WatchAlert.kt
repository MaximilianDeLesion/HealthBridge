package io.github.maximiliandelesion.healthbridge.watch

/**
 * Контракт часы ↔ телефон в Wearable Data Layer (docs/WATCH.md, «Как это устроено»). Те же строки — в
 * android/wear/.../WearLink.kt; меняешь здесь — меняй и там.
 */
object WatchLink {
    const val PATH_BATTERY = "/hb/watch/battery"
    const val PATH_CONFIG = "/hb/watch/config"
    const val KEY_LEVEL = "level"
    const val KEY_CHARGING = "charging"
    const val KEY_AT = "at_ms"
    const val KEY_REASON = "reason"
    const val KEY_THRESHOLD = "threshold"
}

/** Заряд часов, пришедший с часов. [atMs] — когда часы его прочитали, [receivedAtMs] — когда он пришёл на телефон. */
data class WatchReading(val level: Int, val charging: Boolean, val atMs: Long, val receivedAtMs: Long, val reason: String? = null)

/**
 * Настройка «Предупреждать, если заряд часов ниже N %». [pinned] (1.3.1) — закрепить уведомление: смахнули, а заряд
 * всё ещё ниже порога и часы не на зарядке — уведомление сразу появляется снова (без звука).
 */
data class WatchAlertSettings(
    val enabled: Boolean = true,
    val threshold: Int = DEFAULT_THRESHOLD,
    val repeat: Boolean = true,
    val pinned: Boolean = false,
) {
    companion object {
        const val DEFAULT_THRESHOLD = 20
        const val MIN_THRESHOLD = 5
        const val MAX_THRESHOLD = 95
    }
}

/**
 * Что сделать с уведомлением. [alertedAt] — новый заряд последнего уведомления (null — предупреждения нет).
 * [notify] — показать (или обновить) уведомление; [cancel] — убрать его из шторки.
 */
data class AlertDecision(val notify: Boolean, val cancel: Boolean, val alertedAt: Int?)

/**
 * Когда предупреждать (S8). «Ниже порога» — `level < threshold`. Предупреждение одно до зарядки: часы поставили на
 * зарядку или заряд снова не ниже порога — предупреждение снимается и следующее будет при новом падении.
 * С [WatchAlertSettings.repeat] — повтор, когда заряд упал ещё на [REPEAT_STEP] % от прошлого уведомления.
 */
object WatchAlert {
    const val REPEAT_STEP = 10

    fun decide(level: Int, charging: Boolean, s: WatchAlertSettings, alertedAt: Int?): AlertDecision = when {
        !s.enabled || charging || level >= s.threshold -> AlertDecision(notify = false, cancel = alertedAt != null, alertedAt = null)
        alertedAt == null -> AlertDecision(notify = true, cancel = false, alertedAt = level)
        s.repeat && level <= alertedAt - REPEAT_STEP -> AlertDecision(notify = true, cancel = false, alertedAt = level)
        else -> AlertDecision(notify = false, cancel = false, alertedAt = alertedAt)
    }

    /**
     * Уведомление смахнули (или оно было показано незакреплённым, а закрепление включили): показать ли его снова.
     * Да — только пока предупреждение действует: оно включено и закреплено, уведомление было ([alertedAt]), последний
     * заряд ниже порога и часы не на зарядке.
     */
    fun shouldRepost(s: WatchAlertSettings, alertedAt: Int?, last: WatchReading?): Boolean =
        s.enabled && s.pinned && alertedAt != null && last != null && !last.charging && last.level < s.threshold

    /** Порог из поля ввода: число в [MIN_THRESHOLD, MAX_THRESHOLD], иначе null. */
    fun parseThreshold(text: String): Int? = text.trim().removeSuffix("%").trim().toIntOrNull()
        ?.takeIf { it in WatchAlertSettings.MIN_THRESHOLD..WatchAlertSettings.MAX_THRESHOLD }
}
