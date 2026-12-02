package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.catalog.CatalogScanner
import io.github.maximiliandelesion.healthbridge.catalog.EnvironmentProbe
import io.github.maximiliandelesion.healthbridge.report.CatalogReport
import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.HealthConnectInfo
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import io.github.maximiliandelesion.healthbridge.report.TypeEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit

data class ScanProgress(val done: Int, val total: Int, val currentTitle: String?)

data class CatalogUiState(
    val appVersion: String = "",
    val device: DeviceInfo? = null,
    val healthConnect: HealthConnectInfo? = null,
    val samsungHealth: SamsungHealthInfo? = null,
    val types: List<TypeEntry>? = null,
    val progress: ScanProgress? = null,
    val permissionsToRequest: Set<String> = emptySet(),
    val error: String? = null,
) {
    val scanning: Boolean get() = progress != null

    fun toReport(now: Instant = Instant.now()): CatalogReport? {
        val d = device ?: return null
        val hc = healthConnect ?: return null
        val sh = samsungHealth ?: return null
        return CatalogReport(
            appVersion = appVersion,
            generatedAtUtc = now.truncatedTo(ChronoUnit.SECONDS).toString(),
            device = d,
            healthConnect = hc,
            samsungHealth = sh,
            scanned = types != null,
            types = types.orEmpty(),
        )
    }
}

class CatalogViewModel(app: Application) : AndroidViewModel(app) {
    private val probe = EnvironmentProbe(app)
    private val _state = MutableStateFlow(CatalogUiState())
    val state: StateFlow<CatalogUiState> = _state.asStateFlow()
    private var scanJob: Job? = null

    val environment: EnvironmentProbe get() = probe

    init {
        refreshEnvironment()
    }

    /** Обновить сведения об устройстве, HC и Samsung Health (вызывается при каждом возврате на экран). */
    fun refreshEnvironment() {
        viewModelScope.launch {
            val client = probe.hcClientOrNull()
            val hc = probe.healthConnect(client)
            val perms = client?.let { runCatching { CatalogScanner(it).permissionsToRequest() }.getOrNull() }.orEmpty()
            _state.update {
                it.copy(
                    appVersion = probe.appVersion(),
                    device = probe.device(),
                    healthConnect = hc,
                    samsungHealth = probe.samsungHealth(),
                    permissionsToRequest = perms,
                )
            }
        }
    }

    fun scan() {
        if (scanJob?.isActive == true) return
        val client = probe.hcClientOrNull() ?: run {
            _state.update { it.copy(error = "Health Connect недоступен — каталог построить нельзя.") }
            return
        }
        scanJob = viewModelScope.launch {
            _state.update { it.copy(error = null, progress = ScanProgress(0, 0, null)) }
            try {
                val types = CatalogScanner(client).scan { done, total, current ->
                    _state.update { it.copy(progress = ScanProgress(done, total, current?.title)) }
                }
                val hc = probe.healthConnect(client)
                _state.update { it.copy(types = types, healthConnect = hc, progress = null) }
            } catch (e: Exception) {
                _state.update { it.copy(progress = null, error = "Не удалось построить каталог: ${e.javaClass.simpleName}") }
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }
    }
}
