package io.github.maximiliandelesion.healthbridge.sdkprobe

import android.app.Activity
import android.content.Context

/** Заглушка: APK собран без библиотеки Samsung Health Data SDK (AAR нет в android/libs/). */
@Suppress("UNUSED_PARAMETER")
class SamsungSdkProbeImpl(context: Context) : SamsungSdkProbe {
    override val included: Boolean = false
    override val sdkVersion: String? = null

    override suspend fun checkConnection() = SdkConnection(SdkConnectionStatus.NOT_INCLUDED)

    override suspend fun requestPermissions(activity: Activity) = SdkConnection(SdkConnectionStatus.NOT_INCLUDED)

    override fun resolveConnectionError(activity: Activity): Boolean = false

    override suspend fun scan(onProgress: (done: Int, total: Int, title: String?) -> Unit) =
        SdkScanResult(types = emptyList())
}
