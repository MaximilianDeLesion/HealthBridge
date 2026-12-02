package io.github.maximiliandelesion.healthbridge.sdkprobe

/** Понятные подсказки к ошибкам Samsung Health Data SDK (по имени кода ErrorCode в тексте ошибки). */
object SdkHints {
    const val GUIDE_URL = "https://github.com/MaximilianDeLesion/HealthBridge/blob/main/docs/SDK_SETUP.md"

    const val DEVELOPER_MODE_STEPS =
        "Samsung Health → ⋮ → Настройки → О Samsung Health → быстро нажмите на строку версии 10 раз → " +
            "«Developer mode (Samsung Health Data SDK)» → примите уведомление → включите «Developer Mode for Data Read»."

    private val codeRegex = Regex("ERR_[A-Z_]+")

    fun errorCode(error: String?): String? = error?.let { codeRegex.find(it)?.value }

    /** Подсказка к состоянию подключения; null — подсказка не нужна. */
    fun forConnection(c: SdkConnection?): String? {
        c ?: return null
        return when (c.status) {
            SdkConnectionStatus.NOT_INCLUDED -> null
            SdkConnectionStatus.CONNECTED ->
                if (c.missing.isNotEmpty()) "Нажмите «Разрешения SDK» и разрешите чтение всех типов." else null
            SdkConnectionStatus.ERROR -> forCode(errorCode(c.error)) ?: when (c.error) {
                "Timeout" -> "Samsung Health не ответил. Откройте Samsung Health один раз и повторите."
                else -> "Не удалось подключиться к Samsung Health. Проверьте режим разработчика: $DEVELOPER_MODE_STEPS"
            }
        }
    }

    fun forCode(code: String?): String? = when (code) {
        // Приложение не зарегистрировано у Samsung: без партнёрства SDK работает только в режиме разработчика.
        "ERR_ACCESS_CONTROL", "ERR_INVALID_CALLER", "ERR_INVALID_PLATFORM_SIGNATURE" ->
            "Похоже, режим разработчика Samsung Health выключен (он может выключиться после обновления Samsung Health). " +
                DEVELOPER_MODE_STEPS
        "ERR_PLATFORM_NOT_INSTALLED" -> "Samsung Health не установлен — поставьте его из Galaxy Store или Google Play."
        "ERR_OLD_VERSION_PLATFORM" -> "Samsung Health устарел — обновите его (нужна 6.30.2 или новее). Кнопка «Исправить» откроет обновление."
        "ERR_PLATFORM_DISABLED" -> "Samsung Health отключён в настройках Android — включите его."
        "ERR_PLATFORM_NOT_INITIALIZED" -> "Откройте Samsung Health, войдите в аккаунт и примите условия, затем повторите."
        "ERR_CHILD_ACCOUNT_ACCESS" -> "Для детского аккаунта Samsung доступ к данным через SDK закрыт."
        "ERR_NO_USER_PERMISSION" -> "Нет разрешения — нажмите «Разрешения SDK»."
        "ERR_CONNECTION_FAIL", "ERR_CONNECTION_TIMEOUT", "ERR_PLATFORM_DISCONNECTED", "ERR_INTERRUPTED" ->
            "Связь с Samsung Health прервалась. Откройте Samsung Health и повторите."
        else -> null
    }

    /** Подсказка по ошибкам чтения типов (если подключение прошло, но чтение запрещено). */
    fun forScan(scan: SdkScanResult?): String? {
        scan ?: return null
        val codes = scan.types.mapNotNull { errorCode(it.error) }.toSet()
        return codes.firstNotNullOfOrNull { forCode(it) }
    }
}
