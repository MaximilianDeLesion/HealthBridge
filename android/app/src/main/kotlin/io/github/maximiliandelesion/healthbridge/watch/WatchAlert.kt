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
 * [notify] — показать (или обновить) уведомление; [cancel] — убрать его из шторки; [dismissed] — новое значение
 * отметки «пользователь смахнул»; [reason] — причина для журнала (без значений здоровья).
 */
data class AlertDecision(
    val notify: Boolean,
    val cancel: Boolean,
    val alertedAt: Int?,
    val dismissed: Boolean = false,
    val reason: String = "",
)

/**
 * Когда предупреждать (S8). «Ниже порога» — `level < threshold`. Предупреждение одно до зарядки: часы поставили на
 * зарядку или заряд снова не ниже порога — предупреждение снимается и следующее будет при новом падении.
 * С [WatchAlertSettings.repeat] — повтор, когда заряд упал ещё на [REPEAT_STEP] % от прошлого уведомления.
 *
 * 1.3.2: решение учитывает, есть ли уведомление в шторке на самом деле ([visible]). Отметка «уже предупредили»
 * хранится в настройках и переживает перезапуск, а само уведомление может пропасть без участия пользователя: канал
 * 1.3.0 удалён при обновлении, приложение остановили, показать не удалось. Тогда предупреждение показывается снова.
 * Не показывается снова только то, что пользователь смахнул сам ([dismissed]) — до зарядки или падения на 10 %.
 */
object WatchAlert {
    const val REPEAT_STEP = 10

    fun decide(
        level: Int,
        charging: Boolean,
        s: WatchAlertSettings,
        alertedAt: Int?,
        visible: Boolean = alertedAt != null,
        dismissed: Boolean = false,
    ): AlertDecision = when {
        !s.enabled -> AlertDecision(false, alertedAt != null || visible, null, reason = "предупреждение выключено")
        charging -> AlertDecision(false, alertedAt != null || visible, null, reason = "часы на зарядке")
        level >= s.threshold -> AlertDecision(false, alertedAt != null || visible, null, reason = "заряд не ниже порога ${s.threshold} %")
        alertedAt == null -> AlertDecision(true, false, level, reason = "заряд стал ниже порога ${s.threshold} %")
        s.repeat && level <= alertedAt - REPEAT_STEP -> AlertDecision(true, false, level, reason = "заряд упал ещё на $REPEAT_STEP %")
        !visible && !dismissed -> AlertDecision(true, false, alertedAt, reason = "уведомления нет в шторке, хотя его не смахивали — показываю снова")
        dismissed -> AlertDecision(false, false, alertedAt, dismissed = true,
            reason = "смахнуто — снова при падении на $REPEAT_STEP % или после зарядки")
        else -> AlertDecision(false, false, alertedAt, reason = "уже показано")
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
