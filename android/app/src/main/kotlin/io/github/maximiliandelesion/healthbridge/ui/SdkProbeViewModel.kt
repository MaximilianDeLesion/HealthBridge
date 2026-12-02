package io.github.maximiliandelesion.healthbridge.ui

import android.app.Activity
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import io.github.maximiliandelesion.healthbridge.sdkprobe.SamsungSdkProbe
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkConnection
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkProbeReport
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkScanResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit

data class SdkProbeUiState(
    val included: Boolean,
    val sdkVersion: String?,
    val connection: SdkConnection? = null,
    val scan: SdkScanResult? = null,
    val progress: ScanProgress? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    fun toReport(appVersion: String, device: DeviceInfo?, sh: SamsungHealthInfo?, now: Instant = Instant.now()) =
        SdkProbeReport(
            appVersion = appVersion,
            generatedAtUtc = now.truncatedTo(ChronoUnit.SECONDS).toString(),
            device = device,
            samsungHealth = sh,
            sdkIncluded = included,
            sdkVersion = sdkVersion,
            connection = connection,
            scan = scan,
        )
}

class SdkProbeViewModel(app: Application) : AndroidViewModel(app) {
    private val probe = SamsungSdkProbe.create(app)
    private val _state = MutableStateFlow(SdkProbeUiState(probe.included, probe.sdkVersion))
    val state: StateFlow<SdkProbeUiState> = _state.asStateFlow()
    private var job: Job? = null

    private fun launchBusy(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = "Ошибка пробы: ${e.javaClass.simpleName}") }
            } finally {
                _state.update { it.copy(busy = false, progress = null) }
            }
        }
    }

    fun connect() = launchBusy {
        val c = probe.checkConnection()
        _state.update { it.copy(connection = c) }
    }

    fun requestPermissions(activity: Activity) = launchBusy {
        val c = probe.requestPermissions(activity)
        _state.update { it.copy(connection = c) }
    }

    fun resolve(activity: Activity): Boolean = probe.resolveConnectionError(activity)

    fun scan() = launchBusy {
        val c = probe.checkConnection()
        _state.update { it.copy(connection = c, progress = ScanProgress(0, 0, null)) }
        val result = probe.scan { done, total, title ->
            _state.update { it.copy(progress = ScanProgress(done, total, title)) }
        }
        _state.update { it.copy(scan = result) }
    }
}
