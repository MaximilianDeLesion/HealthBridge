package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/** Поиск ПК через NsdManager (ТЗ A-13): обнаружение `_healthbridge._tcp`, разрешение адреса и TXT. */
class NsdFinder(context: Context) : ServiceFinder {
    private val nsd: NsdManager = context.applicationContext.getSystemService(NsdManager::class.java)

    override suspend fun find(timeoutMs: Long, accept: (FoundService) -> Boolean): List<FoundService> {
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                found.trySend(info)
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                found.close(IOException("NSD discovery failed: $errorCode"))
            }

            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onServiceLost(info: NsdServiceInfo?) = Unit
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        val out = ArrayList<FoundService>()
        try {
            withTimeoutOrNull(timeoutMs) {
                for (info in found) {
                    val s = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(info) } ?: continue
                    if (accept(s)) {
                        out += s
                        break // ПК один; первой подходящей службы достаточно
                    }
                }
            }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        return out
    }

    private suspend fun resolve(info: NsdServiceInfo): FoundService? =
        if (Build.VERSION.SDK_INT >= 34) resolveNew(info) else resolveOld(info)

    @Suppress("DEPRECATION")
    private suspend fun resolveOld(info: NsdServiceInfo): FoundService? = suspendCancellableCoroutine { cont ->
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onServiceResolved(si: NsdServiceInfo) {
                if (cont.isActive) cont.resume(toFound(si, listOfNotNull(si.host)))
            }
        })
    }

    @RequiresApi(34)
    private suspend fun resolveNew(info: NsdServiceInfo): FoundService? = suspendCancellableCoroutine { cont ->
        val direct = Executor { it.run() }
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onServiceUpdated(si: NsdServiceInfo) {
                val s = toFound(si, si.hostAddresses) ?: return
                if (cont.isActive) cont.resume(s)
                runCatching { nsd.unregisterServiceInfoCallback(this) }
            }

            override fun onServiceLost() = Unit
            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        nsd.registerServiceInfoCallback(info, direct, cb)
        cont.invokeOnCancellation { runCatching { nsd.unregisterServiceInfoCallback(cb) } }
    }

    private fun toFound(si: NsdServiceInfo, addresses: List<InetAddress>): FoundService? {
        val host = addresses.firstOrNull { it is Inet4Address }?.hostAddress ?: return null
        val txt = si.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
        return FoundService(host, si.port, txt)
    }

    companion object {
        const val SERVICE_TYPE = "_healthbridge._tcp"
        private const val RESOLVE_TIMEOUT_MS = 4_000L
    }
}
