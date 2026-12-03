package io.github.maximiliandelesion.healthbridge.diag

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.health.connect.client.HealthConnectClient
import io.github.maximiliandelesion.healthbridge.sync.HcSource
import io.github.maximiliandelesion.healthbridge.sync.RetryPolicy
import io.github.maximiliandelesion.healthbridge.sync.SamsungSdkSource
import io.github.maximiliandelesion.healthbridge.sync.SdkKind
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import io.github.maximiliandelesion.healthbridge.work.SyncService
import kotlinx.coroutines.CancellationException
import java.net.Inet4Address

/** Состояние телефона для шагов 1–3 цепочки (ТЗ, раздел 7). Не из главного потока. */
object EnvProbe {
    private const val SHEALTH = "com.sec.android.app.shealth"
    private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Без обращения к SDK и Health Connect: сеть, сопряжение, очередь, неудачные попытки. */
    fun light(context: Context): EnvSnapshot {
        val app = context.applicationContext
        val store = SyncStore(app)
        val outbox = SyncRunner.outbox(app)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val n = cm?.activeNetwork
        val caps = n?.let { cm.getNetworkCapabilities(it) }
        val ip = n?.let { cm.getLinkProperties(it) }?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        val pm = app.getSystemService(PowerManager::class.java)
        val link = store.endpoint
        return EnvSnapshot(
            nowMs = System.currentTimeMillis(),
            wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
            noNetwork = caps == null,
            unmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ?: true,
            vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
            phoneIp = ip,
            shealthVersion = runCatching { app.packageManager.getPackageInfo(SHEALTH, 0).versionName ?: "?" }.getOrNull(),
            notificationsOk = NotificationManagerCompat.from(app).areNotificationsEnabled(),
            localNetworkOk = Build.VERSION.SDK_INT < 37 || app.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED,
            batteryOk = pm?.isIgnoringBatteryOptimizations(app.packageName) ?: true,
            paired = link != null,
            tokenBroken = link == null && store.tokenBroken,
            pcLabel = link?.label,
            mode = store.mode.key,
            cellularAllowed = store.cellularAllowed,
            serverUrl = store.server?.url,
            autoEnabled = store.autoEnabled,
            reliableEnabled = store.reliableEnabled,
            serviceRunning = SyncService.running,
            queueBatches = outbox.size,
            queueBytes = outbox.bytes,
            failCount = store.failCount,
            failSinceMs = store.failSince?.toEpochMilli(),
            nextRetryMs = RetryPolicy.nextAt(store.failCount, store.lastFailAt)?.toEpochMilli(),
        )
    }

    /** Полная проверка: ещё разрешения Samsung Health Data SDK и Health Connect. */
    suspend fun full(context: Context): EnvSnapshot {
        val app = context.applicationContext
        val base = light(app)
        val sdk = SamsungSdkSource.create(app)
        var sdkGranted: Int? = null
        var sdkError: String? = null
        if (sdk.included) {
            try {
                sdkGranted = sdk.grantedKinds().size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sdkError = e.javaClass.simpleName
            }
        }
        val hcStatus = when (HealthConnectClient.getSdkStatus(app)) {
            HealthConnectClient.SDK_AVAILABLE -> "available"
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "update_required"
            else -> "not_installed"
        }
        var hcGranted = 0
        val hcTotal = HcSource.specs.size + 1
        if (hcStatus == "available") {
            val hc = HcSource(HealthConnectClient.getOrCreate(app))
            val granted = runCatching { hc.grantedPermissions() }.getOrDefault(emptySet())
            hcGranted = HcSource.specs.count { hc.permission(it) in granted } +
                if (granted.any { it.endsWith("READ_STEPS") }) 1 else 0
        }
        return base.copy(
            sdkIncluded = sdk.included, sdkGranted = sdkGranted, sdkError = sdkError, sdkTotal = SdkKind.entries.size,
            hcStatus = hcStatus, hcGranted = hcGranted, hcTotal = hcTotal,
        )
    }
}
