package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.ConnectionSwitch
import io.github.maximiliandelesion.healthbridge.sync.PairCode
import io.github.maximiliandelesion.healthbridge.sync.PairLink
import io.github.maximiliandelesion.healthbridge.sync.ServerLink
import io.github.maximiliandelesion.healthbridge.sync.ServerPairLink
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

/** Смена подключения ждёт подтверждения (диалог): что будет потеряно. */
data class PendingSwitch(val to: ConnMode, val queued: Int, val fromPaired: Boolean)

data class SyncUiState(
    val sdkIncluded: Boolean,
    /** Сопряжённый ПК (может быть и не активным подключением). */
    val paired: PcLink? = null,
    /** Активное подключение и сопряжённый сервер (S10). */
    val mode: ConnMode = ConnMode.PC,
    val server: ServerLink? = null,
    /** Сервер: отправлять и через мобильный интернет. */
    val cellularAllowed: Boolean = true,
    /** Ручной ввод адреса сервера (`https://…` или ссылка healthbridge://pair…). */
    val serverUrl: String = "",
    val pendingSwitch: PendingSwitch? = null,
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
    /** 1.3.1: уведомление службы в обычном виде (false — свёрнуто). */
    val statusNotification: Boolean = true,
    val serviceRunning: Boolean = false,
    /** Размер очереди на телефоне, байт (предупреждение при 80 % от предела). */
    val pendingBytes: Long = 0,
    /** Попыток отправки пакета подряд (A-16). */
    val sendAttempts: String = io.github.maximiliandelesion.healthbridge.sync.RetryPolicy.DEFAULT_ATTEMPTS.toString(),
    /** ПК недоступен столько попыток подряд; следующая по расписанию. */
    val failCount: Int = 0,
    val nextRetryAt: String? = null,
) {
    val isServer: Boolean get() = mode == ConnMode.SERVER

    /** Активное подключение сопряжено. */
    val connected: Boolean get() = if (isServer) server != null else paired != null

    /** Имя того, куда уходят данные: имя сервера или ПК, иначе адрес. */
    val peerName: String? get() = if (isServer) server?.let { it.name ?: it.host } else paired?.let { it.name ?: it.host }
}

class SyncViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SyncStore(app)
    private val sdk = SamsungSdkSource.create(app)
    private val _state = MutableStateFlow(
        SyncUiState(
            sdkIncluded = sdk.included,
            paired = store.pc,
            mode = store.mode,
            server = store.server,
            cellularAllowed = store.cellularAllowed,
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
                mode = store.mode,
                server = store.server,
                cellularAllowed = store.cellularAllowed,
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
                statusNotification = store.statusNotificationShown,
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
        if (!s.connected || !store.autoEnabled || (!s.isServer && !s.localNetworkOk) || s.busy || SyncRunner.busy) return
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

    /** «Показывать статус подключения»: уведомление службы перевыставляется в нужном канале сразу. */
    fun setStatusNotification(shown: Boolean) {
        store.statusNotificationShown = shown
        _state.update { it.copy(statusNotification = shown) }
        io.github.maximiliandelesion.healthbridge.work.SyncService.refresh()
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
    fun pair() {
        val s = _state.value
        val fp = s.checkedFp
        val port = s.port.toIntOrNull()
        val problem = when {
            fp == null -> "сначала «Проверить ПК»"
            port == null -> "Проверьте поле: порт"
            s.key.length != 8 -> "Проверьте поле: ключ — 8 символов"
            else -> null
        }
        if (problem != null) {
            _state.update { it.copy(message = problem) }
            return
        }
        requestMode(ConnMode.PC) { doPair(s.host, port!!, fp!!, s.key, s.checkedName) }
    }

    /**
     * QR-код (A-14): ПК — адрес, порт, отпечаток и ключ, соединение сразу проверяется по отпечатку из кода; сервер —
     * адрес `https://…` и ключ, сертификат проверяет система. Код другого подключения, чем активное, — сначала смена
     * подключения (с предупреждением). Затем первая синхронизация.
     */
    fun onScanned(text: String?) {
        when (val code = text?.let(PairCode::parse)) {
            is PairCode.Server -> {
                val key = code.link.key
                if (key.isNullOrBlank()) {
                    _state.update { it.copy(message = "В QR-коде сервера нет ключа — выполните на сервере healthbridge pair ещё раз") }
                    return
                }
                _state.update { it.copy(serverUrl = code.link.url, key = key, message = null) }
                requestMode(ConnMode.SERVER) { doPairServer(code.link.url, key, code.link.name) }
            }
            is PairCode.Pc -> {
                val link = code.link
                if (link.fp == null || link.key.isNullOrBlank()) {
                    _state.update { it.copy(message = NOT_A_CODE) }
                    return
                }
                _state.update { it.copy(host = link.host, port = link.port.toString(), key = link.key, checkedFp = link.fp,
                    checkedName = link.name, fpFromLink = true, message = null) }
                requestMode(ConnMode.PC) {
                    val hello = PcClient(link.host, link.port, link.fp).hello()
                    doPair(link.host, link.port, link.fp, link.key, hello.name.ifBlank { link.name })
                }
            }
            null -> _state.update { it.copy(message = NOT_A_CODE) }
        }
    }

    /** Ручной ввод адреса сервера: `https://…`, имя хоста или вставленная ссылка healthbridge://pair…&m=server. */
    fun onServerUrl(v: String) {
        val code = (PairCode.parse(v) as? PairCode.Server)?.link
        if (code != null) _state.update { it.copy(serverUrl = code.url, key = code.key ?: it.key, message = null) }
        else _state.update { it.copy(serverUrl = v.trim()) }
    }

    /** Ручное сопряжение с сервером: адрес и ключ; сверять отпечаток не нужно — сертификат проверяет система. */
    fun pairServer() {
        val s = _state.value
        val url = ServerPairLink.normalizeUrl(s.serverUrl)
        if (url == null) {
            _state.update { it.copy(message = "Адрес сервера — https://<имя> (http:// не подходит: данные идут только по TLS)") }
            return
        }
        if (s.key.length != 8) {
            _state.update { it.copy(message = "Проверьте поле: ключ — 8 символов") }
            return
        }
        requestMode(ConnMode.SERVER) { doPairServer(url, s.key, null) }
    }

    private suspend fun doPairServer(url: String, key: String, name: String?) {
        val client = PcClient.forServer(url)
        val hello = client.hello()
        val res = client.pair(key, store.deviceId, deviceName)
        val link = ServerLink(url, hello.name.ifBlank { name ?: "" }.ifBlank { null }, res.deviceToken)
        store.server = link
        store.mode = ConnMode.SERVER
        store.resetSyncState()
        store.clearFailures()
        _state.update { it.copy(server = link, mode = ConnMode.SERVER, key = "", serverUrl = url, summary = null,
            message = "Сопряжено с сервером ${link.name ?: link.host}. Первая загрузка…") }
        runSync(dryRun = false, forceReconcile = false)
        SyncScheduler.ensure(getApplication())
        refreshAuto()
    }

    /** Действие, ждущее подтверждения смены подключения (сопряжение по QR или ничего — выбор в настройках). */
    private var afterSwitch: (suspend () -> Unit)? = null

    /**
     * Сделать [to] активным подключением, затем выполнить [then]. Если есть что терять (очередь, сопряжённое активное
     * подключение) — сначала диалог ([SyncUiState.pendingSwitch]); иначе сразу.
     */
    private fun requestMode(to: ConnMode, then: (suspend () -> Unit)?) {
        val app = getApplication<Application>()
        if (store.mode == to) {
            then?.let { launchBusy(it) }
            return
        }
        val outbox = SyncRunner.outbox(app)
        if (ConnectionSwitch.needsWarning(store, outbox, to)) {
            afterSwitch = then
            _state.update { it.copy(pendingSwitch = PendingSwitch(to, outbox.size, store.endpoint != null)) }
            return
        }
        switchNow(to)
        then?.let { launchBusy(it) }
    }

    /** Выбор подключения в «Настройки → Подключение». */
    fun selectMode(to: ConnMode) = requestMode(to, null)

    fun confirmSwitch() {
        val p = _state.value.pendingSwitch ?: return
        val then = afterSwitch
        afterSwitch = null
        _state.update { it.copy(pendingSwitch = null) }
        if (SyncRunner.busy) {
            _state.update { it.copy(message = "Идёт синхронизация — смените подключение, когда она закончится") }
            return
        }
        switchNow(p.to)
        when {
            then != null -> launchBusy(then)
            // Новое место уже сопряжено — первичная загрузка и сверка сразу.
            store.endpoint != null -> launchBusy { runSync(dryRun = false, forceReconcile = true, source = "смена подключения") }
        }
    }

    fun cancelSwitch() {
        afterSwitch = null
        _state.update { it.copy(pendingSwitch = null) }
    }

    private fun switchNow(to: ConnMode) {
        val app = getApplication<Application>()
        ConnectionSwitch.apply(store, SyncRunner.outbox(app), to)
        io.github.maximiliandelesion.healthbridge.work.BgLog.of(app).add("настройка", "подключение: ${to.titleRu}; очередь очищена, отметки чтения сброшены")
        SyncScheduler.ensure(app, "смена подключения")
        _state.update {
            it.copy(mode = to, summary = null, checkedFp = null, fpFromLink = false,
                message = "Подключение: ${to.titleRu}" + if (store.endpoint == null) ". Сопрягите телефон на вкладке «Синхронизация»" else "")
        }
        refreshAuto()
        onRunFinished?.invoke()
    }

    fun setCellular(enabled: Boolean) {
        store.cellularAllowed = enabled
        SyncScheduler.ensure(getApplication(), "настройка")
        refreshAuto()
    }

    private suspend fun doPair(host: String, port: Int, fp: String, key: String, name: String?) {
        val res = PcClient(host, port, fp).pair(key, store.deviceId, deviceName)
        val link = PcLink(host, port, fp, name, res.deviceToken)
        store.pc = link
        store.mode = ConnMode.PC
        store.lastHost = host
        store.lastPort = port
        store.resetSyncState()
        store.clearFailures()
        _state.update { it.copy(paired = link, key = "", summary = null, message = "Сопряжено с ${name ?: host}. Первая загрузка…") }
        // Первая (полная) загрузка — сразу, с экрана; дальше — автоматически в фоне.
        runSync(dryRun = false, forceReconcile = false)
        SyncScheduler.ensure(getApplication())
        refreshAuto()
    }

    /** Забыть активное подключение (второе сопряжение остаётся). */
    fun forget() {
        val app = getApplication<Application>()
        val server = store.mode == ConnMode.SERVER
        if (server) store.server = null else store.pc = null
        store.clearFailures()
        SyncScheduler.cancel(app)
        SyncRunner.outbox(app).clear()
        _state.update {
            if (server) it.copy(server = null, message = "Сервер забыт. Отзовите устройство и на сервере: healthbridge revoke")
            else it.copy(paired = null, checkedFp = null, fpFromLink = false, message = "ПК забыт. Отзовите устройство и на ПК: healthbridge revoke")
        }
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
        const val NOT_A_CODE = "Это не QR-код сопряжения HealthBridge — откройте на ПК «Сопрячь телефон…» в меню иконки или выполните healthbridge pair на сервере"
        val OPEN_SYNC_EVERY: java.time.Duration = java.time.Duration.ofMinutes(5)
    }

    private fun describe(e: Exception): String = if (store.mode == ConnMode.SERVER) describeServer(e) else describePc(e)

    private fun describeServer(e: Exception): String = when (e) {
        is PcHttpException -> when (e.code) {
            "pair_key_invalid" -> "Ключ неверный, использован или истёк — выполните на сервере healthbridge pair ещё раз"
            "unauthorized" -> "Сервер не узнаёт телефон (отозван?) — сопрягите заново"
            "rate_limited" -> "Сервер временно ограничил попытки (429) — подождите несколько минут"
            else -> "Сервер ответил ${e.status} ${e.code}"
        }
        is IOException -> io.github.maximiliandelesion.healthbridge.sync.ServerLocator.classify(e).reason
        else -> "Ошибка: ${e.javaClass.simpleName}"
    }

    private fun describePc(e: Exception): String = when (e) {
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
