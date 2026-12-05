package io.github.maximiliandelesion.healthbridge.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Каналы и группы уведомлений HealthBridge. Важность канала после создания меняет только пользователь, поэтому
 * предупреждение о заряде часов (1.3.1) — новый канал с IMPORTANCE_HIGH вместо канала 1.3.0 с обычной важностью.
 * Уведомление службы убирается выключением самой службы («Постоянное уведомление о подключении», 1.3.2); канал
 * «свёрнутого» статуса из 1.3.1 удаляется.
 * У службы и предупреждения разные группы: в шторке это два отдельных уведомления, а не одна пачка приложения.
 */
object HbNotify {
    /** Статус службы «связь с сервером / ПК», обычный вид (как до 1.3.1). */
    const val CH_SERVICE = "connection"
    /** Предупреждение о низком заряде часов: всплывает, со звуком и вибрацией по умолчанию. */
    const val CH_WATCH = "watch_battery_alert"
    /** Каналы прежних версий — удаляются: предупреждение 1.3.0 (обычная важность), свёрнутый статус 1.3.1. */
    private val OLD_CHANNELS = listOf("watch_battery", "connection_quiet")

    const val GROUP_SERVICE = "io.github.maximiliandelesion.healthbridge.SERVICE"
    const val GROUP_WATCH = "io.github.maximiliandelesion.healthbridge.WATCH_BATTERY"

    /** Создать (или обновить имена) все каналы. Повторный вызов безопасен: важность существующего канала не меняется. */
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Фоновая отправка", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Пока уведомление есть, HealthBridge отправляет данные, как только появляется подходящая сеть"
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_WATCH, "Заряд часов", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Предупреждение, когда заряд Galaxy Watch ниже порога из настроек HealthBridge"
            enableVibration(true)
            setShowBadge(true)
        })
        OLD_CHANNELS.forEach { runCatching { nm.deleteNotificationChannel(it) } }
    }

    /** Системный экран настроек канала (там его можно выключить совсем). */
    fun channelSettings(context: Context, channel: String): Intent =
        if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
}
