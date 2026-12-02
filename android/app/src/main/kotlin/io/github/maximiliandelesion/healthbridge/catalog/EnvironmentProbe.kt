package io.github.maximiliandelesion.healthbridge.catalog

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.permission.HealthPermission
import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.HcStatus
import io.github.maximiliandelesion.healthbridge.report.HealthConnectInfo
import io.github.maximiliandelesion.healthbridge.report.ReportFormatter
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo

/** Сведения об устройстве, Health Connect и Samsung Health — без чтения данных здоровья. */
class EnvironmentProbe(private val context: Context) {

    fun device(): DeviceInfo = DeviceInfo(
        manufacturer = Build.MANUFACTURER.orEmpty(),
        model = Build.MODEL.orEmpty(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
    )

    fun appVersion(): String = packageInfo(context.packageName)
        ?.let { "${it.versionName} (${PackageInfoCompat.getLongVersionCode(it)})" } ?: "?"

    fun hcStatus(): HcStatus = when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> HcStatus.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HcStatus.UPDATE_REQUIRED
        else -> HcStatus.NOT_INSTALLED
    }

    fun hcClientOrNull(): HealthConnectClient? =
        if (hcStatus() == HcStatus.AVAILABLE) runCatching { HealthConnectClient.getOrCreate(context) }.getOrNull() else null

    @OptIn(ExperimentalMindfulnessSessionApi::class)
    suspend fun healthConnect(client: HealthConnectClient?): HealthConnectInfo {
        val packages = HC_PACKAGES.mapNotNull { pkg -> packageInfo(pkg)?.let { pkg to (it.versionName ?: "?") } }.toMap()
        if (client == null) return HealthConnectInfo(status = hcStatus(), packages = packages)
        val scanner = CatalogScanner(client)
        val features = linkedMapOf(
            "READ_HEALTH_DATA_IN_BACKGROUND" to HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND,
            "READ_HEALTH_DATA_HISTORY" to HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY,
            "SKIN_TEMPERATURE" to HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
            "PLANNED_EXERCISE" to HealthConnectFeatures.FEATURE_PLANNED_EXERCISE,
            "MINDFULNESS_SESSION" to HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        ).mapValues { scanner.isFeatureAvailable(it.value) }
        val granted = runCatching { scanner.grantedPermissions() }.getOrDefault(emptySet())
        return HealthConnectInfo(
            status = HcStatus.AVAILABLE,
            packages = packages,
            features = features,
            backgroundReadGranted = if (features["READ_HEALTH_DATA_IN_BACKGROUND"] == true) {
                HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted
            } else null,
            historyReadGranted = if (features["READ_HEALTH_DATA_HISTORY"] == true) {
                HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted
            } else null,
        )
    }

    fun samsungHealth(): SamsungHealthInfo {
        val info = packageInfo(SAMSUNG_HEALTH_PACKAGE) ?: return SamsungHealthInfo(installed = false)
        return SamsungHealthInfo(
            installed = true,
            versionName = info.versionName,
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            enabled = info.applicationInfo?.enabled,
            meetsDataSdkMinVersion = ReportFormatter.meetsMinVersion(info.versionName, SamsungHealthInfo.DATA_SDK_MIN_VERSION),
        )
    }

    /** Страница Health Connect в Google Play (установка или обновление). */
    fun hcInstallIntent(): Intent = Intent(Intent.ACTION_VIEW).apply {
        setPackage("com.android.vending")
        data = Uri.parse("market://details?id=$HC_PLAY_PACKAGE&url=healthconnect%3A%2F%2Fonboarding")
        putExtra("overlay", true)
        putExtra("callerId", context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun hcInstallWebIntent(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$HC_PLAY_PACKAGE"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun hcSettingsIntent(): Intent =
        HealthConnectClient.getHealthConnectManageDataIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @Suppress("DEPRECATION")
    private fun packageInfo(pkg: String): PackageInfo? = try {
        context.packageManager.getPackageInfo(pkg, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
        const val HC_PLAY_PACKAGE = "com.google.android.apps.healthdata"
        /** Возможные пакеты Health Connect: APK из Google Play (Android 9–13) и системный модуль (Android 14+). */
        val HC_PACKAGES = listOf(
            HC_PLAY_PACKAGE,
            "com.google.android.healthconnect.controller",
            "com.android.healthconnect.controller",
        )
    }
}
