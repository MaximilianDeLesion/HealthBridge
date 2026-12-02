package io.github.maximiliandelesion.healthbridge.sdkprobe

import android.app.Activity
import android.content.Context

/**
 * Проба Samsung Health Data SDK (ТЗ A-2). Только чтение.
 *
 * Реализация `SamsungSdkProbeImpl` лежит в одном из двух каталогов исходников:
 * - `src/samsungSdk/` — с библиотекой Samsung (AAR в `android/libs/`, в git не попадает);
 * - `src/noSamsungSdk/` — заглушка, когда AAR нет (сборка в CI).
 * Какой каталог подключён, решает `app/build.gradle.kts`.
 */
interface SamsungSdkProbe {
    /** true — APK собран с библиотекой SDK. */
    val included: Boolean
    val sdkVersion: String?

    /** Подключиться к Samsung Health и узнать, какие разрешения на чтение выданы. */
    suspend fun checkConnection(): SdkConnection

    /** Показать окно разрешений Samsung Health на все типы, которые читает проба. */
    suspend fun requestPermissions(activity: Activity): SdkConnection

    /** Запустить решение последней ошибки подключения (обновить/включить Samsung Health). false — решения нет. */
    fun resolveConnectionError(activity: Activity): Boolean

    /** Пройти по всем типам: доступность, число записей, период, подробности тренировок. */
    suspend fun scan(onProgress: (done: Int, total: Int, title: String?) -> Unit): SdkScanResult

    companion object {
        fun create(context: Context): SamsungSdkProbe = SamsungSdkProbeImpl(context)
    }
}
