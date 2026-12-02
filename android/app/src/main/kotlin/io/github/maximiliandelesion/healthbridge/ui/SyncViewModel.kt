package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.sync.PairLink
import io.github.maximiliandelesion.healthbridge.sync.PcClient
import io.github.maximiliandelesion.healthbridge.sync.PcHttpException
import io.github.maximiliandelesion.healthbridge.sync.PcLink
import io.github.maximiliandelesion.healthbridge.sync.SamsungSdkSource
import io.github.maximiliandelesion.healthbridge.sync.SyncEngine
import io.github.maximiliandelesion.healthbridge.sync.SyncProgress
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

data class SyncUiState(
    val sdkIncluded: Boolean,
    val paired: PcLink? = null,
    val host: String = "",
    val port: String = "8765",
    val key: String = "",
    /** Отпечаток ПК, полученный при проверке (для сверки глазами перед сопряжением). */
    val checkedFp: String? = null,
    val checkedName: String? = null,
    /** Отпечаток взят из ссылки healthbridge://pair — сверка уже сделана ссылкой. */
    val fpFromLink: Boolean = false,
    val days: String = SyncStore.DEFAULT_DAYS.toString(),
    val busy: Boolean = false,
    val progress: SyncProgress? = null,
    val summary: String? = null,
    val message: String? = null,
)

class SyncViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SyncStore(app)
    private val sdk = SamsungSdkSource.create(app)
    private val _state = MutableStateFlow(
        SyncUiState(
            sdkIncluded = sdk.included,
            paired = store.pc,
            host = store.lastHost,
            port = store.lastPort.toString(),
            days = store.days.toString(),
            summary = store.lastSummary,
        )
    )
    val state: StateFlow<SyncUiState> = _state.asStateFlow()
    private var job: Job? = null

    private val deviceName: String
        get() = runCatching { Settings.Global.getString(getApplication<Application>().contentResolver, "device_name") }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL

    fun onHost(v: String) {
        val link = PairLink.parse(v)
        if (link != null) {
            _state.update {
                it.copy(host = link.host, port = link.port.toString(), key = link.key ?: it.key,
                    checkedFp = link.fp, checkedName = link.name, fpFromLink = link.fp != null, message = null)
            }
        } else {
            _state.update { it.copy(host = v.trim(), checkedFp = null, fpFromLink = false) }
        }
    }

    fun onPort(v: String) = _state.update { it.copy(port = v.filter(Char::isDigit).take(5), checkedFp = null, fpFromLink = false) }
    fun onKey(v: String) = _state.update { it.copy(key = v.uppercase().filter { c -> c.isLetterOrDigit() }.take(8)) }
    fun onDays(v: String) {
        val d = v.filter(Char::isDigit).take(4)
        _state.update { it.copy(days = d) }
        d.toIntOrNull()?.let { if (it > 0) store.days = it }
    }

    private fun launchBusy(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = describe(e)) }
            } finally {
                _state.update { it.copy(busy = false, progress = null) }
            }
        }
    }

    /** Шаг 1: связаться с ПК и показать его отпечаток для сверки. */
    fun check() = launchBusy {
        val s = _state.value
        val port = s.port.toIntOrNull() ?: throw IllegalArgumentException("порт")
        if (s.host.isBlank()) throw IllegalArgumentException("адрес")
        val client = PcClient(s.host, port, pinnedFp = if (s.fpFromLink) s.checkedFp else null)
        val hello = client.hello()
        store.lastHost = s.host
        store.lastPort = port
        _state.update { it.copy(checkedFp = client.seenFingerprint, checkedName = hello.name, message = "ПК найден: ${hello.name}, протокол ${hello.proto}, приёмник ${hello.version}" +
            if (hello.features.containsAll(listOf(SyncEngine.FEATURE_DELETED, SyncEngine.FEATURE_PRESENT))) "" else
                ". Приёмник не принимает удаления — обновите и перезапустите его") }
    }

    /** Шаг 2: сопряжение по одноразовому ключу; отпечаток запоминается и дальше проверяется при каждом соединении. */
    fun pair() = launchBusy {
        val s = _state.value
        val fp = s.checkedFp ?: throw IllegalStateException("сначала «Проверить ПК»")
        val port = s.port.toIntOrNull() ?: throw IllegalArgumentException("порт")
        if (s.key.length != 8) throw IllegalArgumentException("ключ — 8 символов")
        val res = PcClient(s.host, port, fp).pair(s.key, store.deviceId, deviceName)
        val link = PcLink(s.host, port, fp, s.checkedName, res.deviceToken)
        store.pc = link
        store.resetSyncState()
        _state.update { it.copy(paired = link, key = "", summary = null, message = "Сопряжено с ${s.checkedName ?: s.host}") }
    }

    fun forget() {
        store.pc = null
        _state.update { it.copy(paired = null, checkedFp = null, fpFromLink = false, message = "ПК забыт. Отзовите устройство и на ПК: healthbridge revoke") }
    }

    fun resetState() {
        store.resetSyncState()
        _state.update { it.copy(summary = null, message = "Следующая синхронизация загрузит ${store.days} дн. заново") }
    }

    fun sync(dryRun: Boolean, forceReconcile: Boolean = false) = launchBusy {
        val app = getApplication<Application>()
        val hc = if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(app) else null
        val engine = SyncEngine(store, sdk, hc)
        val report = engine.run(dryRun, forceReconcile) { p -> _state.update { it.copy(progress = p) } }
        _state.update {
            it.copy(summary = report.summaryText(), message = when {
                report.error != null -> report.error
                report.receiverOutdated -> SyncEngine.OUTDATED_TEXT
                report.ok -> if (dryRun) "Пробный прогон завершён" else "Синхронизация завершена"
                else -> "Есть ошибки — см. итог ниже; данные этих типов уйдут при следующей синхронизации"
            })
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is IllegalArgumentException -> "Проверьте поле: ${e.message}"
        is IllegalStateException -> e.message ?: "Ошибка"
        is PcHttpException -> when (e.code) {
            "pair_key_invalid" -> "Ключ неверный, использован или истёк — запустите на ПК healthbridge pair ещё раз"
            "forbidden_network" -> "ПК отклонил подключение: телефон не в его локальной сети"
            "unauthorized" -> "ПК не узнаёт телефон (отозван?) — сопрягите заново"
            else -> "ПК ответил ${e.status} ${e.code}"
        }
        is ConnectException, is SocketTimeoutException -> "ПК не отвечает: запущен ли healthbridge receiver, открыт ли порт в брандмауэре (частная сеть), тот же Wi-Fi?"
        is UnknownHostException -> "Адрес не найден — введите IP-адрес ПК"
        is javax.net.ssl.SSLException -> "TLS: ${e.javaClass.simpleName} — отпечаток сертификата не совпал или это не приёмник HealthBridge"
        is IOException -> "Сеть: ${e.javaClass.simpleName}"
        else -> "Ошибка: ${e.javaClass.simpleName}"
    }
}
