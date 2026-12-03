package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.sync.PairLink
import io.github.maximiliandelesion.healthbridge.sync.PcClient
import io.github.maximiliandelesion.healthbridge.sync.PcHttpException
import io.github.maximiliandelesion.healthbridge.sync.PcLink
import io.github.maximiliandelesion.healthbridge.sync.SamsungSdkSource
import io.github.maximiliandelesion.healthbridge.sync.SyncEngine
import io.github.maximiliandelesion.healthbridge.sync.SyncProgress
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import io.github.maximiliandelesion.healthbridge.work.SyncScheduler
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
    /** Автосинхронизация в фоне (A-10). */
    val autoEnabled: Boolean = true,
    val autoStatus: String? = null,
    /** Пакетов в очереди на телефоне (A-17). */
    val pending: Int = 0,
    /** Оптимизация батареи для приложения снята (A-11). */
    val batteryOk: Boolean = true,
    /** Android 17+: разрешение на доступ к локальной сети выдано. */
    val localNetworkOk: Boolean = true,
    /** Последнее событие «Wi-Fi подключён» и следующая проверка по расписанию — «дд.ММ ЧЧ:мм». */
    val wifiEventAt: String? = null,
    val nextCheckAt: String? = null,
    /** «Синхронизировать в фоне надёжно» (служба переднего плана) и работает ли она сейчас. */
    val reliableEnabled: Boolean = true,
    val serviceRunning: Boolean = false,
    /** Размер очереди на телефоне, байт (предупреждение при 80 % от предела). */
    val pendingBytes: Long = 0,
    /** Попыток отправки пакета подряд (A-16). */
    val sendAttempts: String = io.github.maximiliandelesion.healthbridge.sync.RetryPolicy.DEFAULT_ATTEMPTS.toString(),
    /** ПК недоступен столько попыток подряд; следующая по расписанию. */
    val failCount: Int = 0,
    val nextRetryAt: String? = null,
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
            sendAttempts = store.sendAttempts.toString(),
        )
    )
    val state: StateFlow<SyncUiState> = _state.asStateFlow()
    private var job: Job? = null

    /** Прогон с экрана закончился — обновить экран отладки. */
    var onRunFinished: (() -> Unit)? = null

    init {
        refreshAuto()
    }

    /** Обновить сведения об автосинхронизации: очередь, итог фоновой попытки, батарея, доступ к сети. */
    fun refreshAuto() {
        val app = getApplication<Application>()
        val pm = app.getSystemService(PowerManager::class.java)
        val lan = Build.VERSION.SDK_INT < 37 ||
            app.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED
        _state.update {
            it.copy(
                paired = store.pc,
                autoEnabled = store.autoEnabled,
                autoStatus = store.autoStatus,
                pending = SyncRunner.outbox(app).size,
                pendingBytes = SyncRunner.outbox(app).bytes,
                failCount = store.failCount,
                nextRetryAt = io.github.maximiliandelesion.healthbridge.sync.RetryPolicy.nextAt(store.failCount, store.lastFailAt)?.let(::fmt),
                batteryOk = pm?.isIgnoringBatteryOptimizations(app.packageName) ?: true,
                localNetworkOk = lan,
                wifiEventAt = store.wifiEventAt?.let(::fmt),
                reliableEnabled = store.reliableEnabled,
                serviceRunning = io.github.maximiliandelesion.healthbridge.work.SyncService.running,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val next = SyncScheduler.nextPeriodicAt(app)?.let(::fmt)
            _state.update { it.copy(nextCheckAt = next) }
        }
    }

    private fun fmt(t: java.time.Instant): String =
        java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm").format(t.atZone(java.time.ZoneId.systemDefault()))

    /**
     * Открыли приложение: если включено «Автоматически», есть сеть и доступ к ней — синхронизировать сразу
     * (не чаще раза в [OPEN_SYNC_EVERY] и не поверх идущей синхронизации).
     */
    fun syncOnOpen() {
        val s = _state.value
        if (s.paired == null || !store.autoEnabled || !s.localNetworkOk || s.busy || SyncRunner.busy) return
        val recent = store.lastOkAt?.let { java.time.Duration.between(it, java.time.Instant.now()) < OPEN_SYNC_EVERY } == true
        if (recent && SyncRunner.outbox(getApplication()).size == 0) return
        launchBusy { runSync(dryRun = false, forceReconcile = false, source = "открытие приложения") }
    }

    /** Открыли приложение: запустить службу надёжного режима (с экрана это разрешено всегда). */
    fun ensureBackground() {
        SyncScheduler.ensure(getApplication(), "открытие приложения")
        refreshAuto()
    }

    fun setReliable(enabled: Boolean) {
        store.reliableEnabled = enabled
        SyncScheduler.ensure(getApplication(), "настройка")
        viewModelScope.launch {
            kotlinx.coroutines.delay(500) // служба отмечается работающей в onCreate
            refreshAuto()
        }
    }

    fun onSendAttempts(v: String) {
        val d = v.filter(Char::isDigit).take(2)
        _state.update { it.copy(sendAttempts = d) }
        d.toIntOrNull()?.let { if (it > 0) store.sendAttempts = it }
    }

    fun setAuto(enabled: Boolean) {
        store.autoEnabled = enabled
        SyncScheduler.ensure(getApplication())
        refreshAuto()
    }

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
        doPair(s.host, port, fp, s.key, s.checkedName)
    }

    /**
     * QR-код с ПК (A-14): в нём адрес, порт, отпечаток и ключ — соединение сразу проверяется по отпечатку
     * из кода, сверять глазами не нужно. Затем первая синхронизация.
     */
    fun onScanned(text: String?) {
        val link = text?.let(PairLink::parse)
        if (link?.fp == null || link.key.isNullOrBlank()) {
            _state.update { it.copy(message = "Это не QR-код сопряжения HealthBridge — откройте на ПК «Сопрячь телефон…» в меню иконки") }
            return
        }
        _state.update { it.copy(host = link.host, port = link.port.toString(), key = link.key, checkedFp = link.fp,
            checkedName = link.name, fpFromLink = true, message = null) }
        launchBusy {
            val hello = PcClient(link.host, link.port, link.fp).hello()
            doPair(link.host, link.port, link.fp, link.key, hello.name.ifBlank { link.name })
        }
    }

    private suspend fun doPair(host: String, port: Int, fp: String, key: String, name: String?) {
        val res = PcClient(host, port, fp).pair(key, store.deviceId, deviceName)
        val link = PcLink(host, port, fp, name, res.deviceToken)
        store.pc = link
        store.lastHost = host
        store.lastPort = port
        store.resetSyncState()
        _state.update { it.copy(paired = link, key = "", summary = null, message = "Сопряжено с ${name ?: host}. Первая загрузка…") }
        // Первая (полная) загрузка — сразу, с экрана; дальше — автоматически в фоне.
        runSync(dryRun = false, forceReconcile = false)
        SyncScheduler.ensure(getApplication())
        refreshAuto()
    }

    fun forget() {
        val app = getApplication<Application>()
        store.pc = null
        store.clearFailures()
        SyncScheduler.cancel(app)
        SyncRunner.outbox(app).clear()
        _state.update { it.copy(paired = null, checkedFp = null, fpFromLink = false, message = "ПК забыт. Отзовите устройство и на ПК: healthbridge revoke") }
        refreshAuto()
    }

    fun resetState() {
        store.resetSyncState()
        _state.update { it.copy(summary = null, message = "Следующая синхронизация загрузит ${store.days} дн. заново") }
    }

    fun sync(dryRun: Boolean, forceReconcile: Boolean = false) = launchBusy { runSync(dryRun, forceReconcile) }

    private suspend fun runSync(dryRun: Boolean, forceReconcile: Boolean, source: String = "кнопка") {
        if (SyncRunner.busy) _state.update { it.copy(message = "Идёт фоновая синхронизация — подождите…") }
        val report = try {
            SyncRunner.run(getApplication(), dryRun, forceReconcile, source = source) { p -> _state.update { it.copy(progress = p) } }
        } finally {
            withContext(Dispatchers.Main) { onRunFinished?.invoke() }
        } ?: return
        if (!dryRun) {
            io.github.maximiliandelesion.healthbridge.work.BgLog.of(getApplication())
                .add(source, io.github.maximiliandelesion.healthbridge.work.SyncWorker.shortText(report),
                    io.github.maximiliandelesion.healthbridge.work.SyncWorker.levelOf(report))
        }
        _state.update {
            it.copy(summary = report.summaryText(), message = when {
                report.error != null -> report.error
                report.stopped != null -> report.stopped
                report.receiverOutdated -> SyncEngine.OUTDATED_TEXT
                report.ok -> if (dryRun) "Пробный прогон завершён" else "Синхронизация завершена"
                else -> "Есть ошибки — см. итог ниже; данные этих типов уйдут при следующей синхронизации"
            })
        }
        refreshAuto()
    }

    companion object {
        val OPEN_SYNC_EVERY: java.time.Duration = java.time.Duration.ofMinutes(5)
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
