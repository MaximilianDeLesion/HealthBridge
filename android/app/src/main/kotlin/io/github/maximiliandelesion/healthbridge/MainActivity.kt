package io.github.maximiliandelesion.healthbridge

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import io.github.maximiliandelesion.healthbridge.ui.CatalogActions
import io.github.maximiliandelesion.healthbridge.ui.AppModel
import io.github.maximiliandelesion.healthbridge.ui.HealthBridgeApp
import io.github.maximiliandelesion.healthbridge.ui.CatalogViewModel
import io.github.maximiliandelesion.healthbridge.diag.StepAction
import io.github.maximiliandelesion.healthbridge.ui.DebugActions
import io.github.maximiliandelesion.healthbridge.ui.DebugViewModel
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkHints
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkReportFormatter
import io.github.maximiliandelesion.healthbridge.ui.theme.HealthBridgeTheme
import io.github.maximiliandelesion.healthbridge.ui.SdkProbeActions
import io.github.maximiliandelesion.healthbridge.ui.SdkProbeViewModel
import io.github.maximiliandelesion.healthbridge.ui.SyncActions
import io.github.maximiliandelesion.healthbridge.ui.SyncViewModel
import io.github.maximiliandelesion.healthbridge.ui.clipboardReport
import io.github.maximiliandelesion.healthbridge.ui.WatchActions
import io.github.maximiliandelesion.healthbridge.ui.WatchViewModel
import io.github.maximiliandelesion.healthbridge.watch.WatchStore

class MainActivity : ComponentActivity() {
    private val viewModel: CatalogViewModel by viewModels()
    private val sdkViewModel: SdkProbeViewModel by viewModels()
    private val syncViewModel: SyncViewModel by viewModels()
    private val debugViewModel: DebugViewModel by viewModels()
    private val watchViewModel: WatchViewModel by viewModels()

    // D-2: журнал в файл одним действием (система спрашивает только, куда сохранить).
    private val saveLogLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = debugViewModel.logText()
        runCatching { contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } }
            .onSuccess { toast("Журнал сохранён") }
            .onFailure { toast("Не удалось сохранить: ${it.javaClass.simpleName}") }
    }
    private var afterLocalNetwork: (() -> Unit)? = null

    // Android 17+: доступ к локальной сети — отдельное разрешение (иначе соединение с ПК не проходит).
    private val localNetworkLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val next = afterLocalNetwork
        afterLocalNetwork = null
        if (granted) next?.invoke() else toast("Без доступа к локальной сети телефон не увидит ПК")
        syncViewModel.refreshAuto()
    }

    private val permissionsLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        viewModel.refreshEnvironment()
        if (granted.isNotEmpty()) viewModel.scan()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val actions = CatalogActions(
            onRequestPermissions = { requestPermissions() },
            onScan = { viewModel.scan() },
            onCopyReport = { copyReport() },
            onInstallHealthConnect = { openHealthConnectStore() },
            onOpenHealthConnectSettings = { openHealthConnectSettings() },
        )
        val sdkActions = SdkProbeActions(
            onConnect = { sdkViewModel.connect() },
            onRequestPermissions = { sdkViewModel.requestPermissions(this) },
            onResolve = { if (!sdkViewModel.resolve(this)) toast("У этой ошибки нет автоматического решения") },
            onScan = { sdkViewModel.scan() },
            onCopyReport = { copySdkReport() },
            onOpenGuide = {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SdkHints.GUIDE_URL))) }
                    .onFailure { toast("Не удалось открыть браузер: ${SdkHints.GUIDE_URL}") }
            },
        )
        val syncActions = SyncActions(
            onHost = syncViewModel::onHost,
            onPort = syncViewModel::onPort,
            onKey = syncViewModel::onKey,
            onDays = syncViewModel::onDays,
            onCheck = { withLocalNetwork { syncViewModel.check() } },
            onPair = { withLocalNetwork { syncViewModel.pair() } },
            onSendAttempts = syncViewModel::onSendAttempts,
            onReconcile = { withLocalNetwork { syncViewModel.sync(dryRun = false, forceReconcile = true) } },
            onForget = { syncViewModel.forget() },
            onReset = { syncViewModel.resetState() },
            onScanQr = { withLocalNetwork { scanQr() } },
            onAuto = { syncViewModel.setAuto(it) },
            onBattery = { requestIgnoreBattery() },
            onAppSettings = { openAppSettings() },
            onLocalNetwork = { withLocalNetwork { syncViewModel.refreshAuto() } },
            onReliable = { syncViewModel.setReliable(it); if (it) askNotifications(force = true) },
            onServerUrl = syncViewModel::onServerUrl,
            onPairServer = { syncViewModel.pairServer() },
            onMode = { syncViewModel.selectMode(it) },
            onCellular = { syncViewModel.setCellular(it) },
            onConfirmSwitch = { syncViewModel.confirmSwitch(); debugViewModel.refresh() },
            onCancelSwitch = { syncViewModel.cancelSwitch() },
            onStatusNotification = { syncViewModel.setStatusNotification(it) },
            onStatusChannelSettings = {
                io.github.maximiliandelesion.healthbridge.work.HbNotify.ensureChannels(this)
                val ch = io.github.maximiliandelesion.healthbridge.work.HbNotify.serviceChannel(syncViewModel.state.value.statusNotification)
                runCatching { startActivity(io.github.maximiliandelesion.healthbridge.work.HbNotify.channelSettings(this, ch)) }
                    .onFailure { openAppSettings() }
            },
        )
        syncViewModel.onRunFinished = { debugViewModel.refresh() }
        val debugActions = DebugActions(
            onCheck = { withLocalNetwork { debugViewModel.check() } },
            onSync = { withLocalNetwork { syncViewModel.sync(dryRun = false) } },
            onDryRun = { withLocalNetwork { syncViewModel.sync(dryRun = true) } },
            onCopyReport = { copyText("HealthBridge: отчёт отладки", debugViewModel.reportText(), "Отчёт отладки скопирован") },
            onStepAction = ::onStepAction,
            onToggle = debugViewModel::toggle,
            onLogStep = debugViewModel::setLogStep,
            onProblemsOnly = debugViewModel::setProblemsOnly,
            onCopyLog = { copyText("HealthBridge: журнал", debugViewModel.logText(), "Журнал скопирован") },
            onSaveLog = { saveLogLauncher.launch("healthbridge-log-${java.time.LocalDate.now()}.txt") },
            onClearLog = debugViewModel::clearLog,
            onTogglePreview = debugViewModel::togglePreview,
        )
        val watchActions = WatchActions(
            onAlert = { on ->
                watchViewModel.set(watchViewModel.state.value.settings.copy(enabled = on))
                if (on) askNotifications(force = true, forWatch = true)
            },
            onThreshold = { t -> watchViewModel.set(watchViewModel.state.value.settings.copy(threshold = t)) },
            onRepeat = { on -> watchViewModel.set(watchViewModel.state.value.settings.copy(repeat = on)) },
            onPinned = { on -> watchViewModel.set(watchViewModel.state.value.settings.copy(pinned = on)) },
            onOpenGuide = {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WatchViewModel.GUIDE_URL))) }
                    .onFailure { toast("Не удалось открыть браузер: ${WatchViewModel.GUIDE_URL}") }
            },
        )
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val watchState by watchViewModel.state.collectAsStateWithLifecycle()
            val sdkState by sdkViewModel.state.collectAsStateWithLifecycle()
            val syncState by syncViewModel.state.collectAsStateWithLifecycle()
            val debugState by debugViewModel.state.collectAsStateWithLifecycle()
            HealthBridgeTheme {
                HealthBridgeApp(AppModel(state, actions, sdkState, sdkActions, syncState, syncActions, debugState, debugActions, watchState, watchActions))
            }
        }
    }

    /** Кнопка у шага цепочки: исправить причину или повторить с этого шага (D-3). */
    private fun onStepAction(a: StepAction) {
        when (a) {
            StepAction.WIFI_SETTINGS -> runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                .onFailure { toast("Не удалось открыть настройки Wi-Fi") }
            StepAction.SDK_PERMISSIONS -> sdkViewModel.requestPermissions(this)
            StepAction.HC_PERMISSIONS -> requestPermissions()
            StepAction.INSTALL_HC -> openHealthConnectStore()
            StepAction.LOCAL_NETWORK -> withLocalNetwork { debugViewModel.refresh() }
            StepAction.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) notificationsLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openAppSettings()
            StepAction.BATTERY -> requestIgnoreBattery()
            StepAction.PAIR -> withLocalNetwork { scanQr() }
            StepAction.CHECK_PC -> withLocalNetwork { debugViewModel.check() }
            StepAction.DRY_RUN -> withLocalNetwork { syncViewModel.sync(dryRun = true) }
            StepAction.SYNC -> withLocalNetwork { syncViewModel.sync(dryRun = false) }
        }
    }

    private fun copyText(label: String, text: String, done: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(done)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironment()
        syncViewModel.ensureBackground()
        syncViewModel.syncOnOpen()
        debugViewModel.refresh()
        watchViewModel.refresh()
        // Один запрос за раз: второй launch поверх открытого диалога система отбросит.
        if (!askNotifications(force = false)) askNotifications(force = false, forWatch = true)
    }

    private val notificationsLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        syncViewModel.refreshAuto()
        debugViewModel.refresh()
    }

    /**
     * Android 13+: без разрешения уведомление службы не видно (служба работает и так). Спрашиваем один раз.
     * [forWatch] — для предупреждения о заряде часов (S8): спрашиваем, когда часы уже присылали заряд.
     */
    private fun askNotifications(force: Boolean, forWatch: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return false
        if (forWatch) {
            val w = WatchStore(this)
            if (!w.settings.enabled || (!force && (w.last == null || w.notificationsAsked))) return false
            w.notificationsAsked = true
        } else {
            val store = io.github.maximiliandelesion.healthbridge.sync.SyncStore(this)
            if (store.endpoint == null || !store.autoEnabled || !store.reliableEnabled) return false
            if (!force && store.notificationsAsked) return false
            store.notificationsAsked = true
        }
        notificationsLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        return true
    }

    /**
     * Сканер QR-кода Google Play services (A-14): камера открывается в его окне, приложению разрешение камеры
     * не нужно. Без Play services — ручной ввод.
     */
    private fun scanQr() {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { syncViewModel.onScanned(it.rawValue) }
            .addOnFailureListener { toast("Сканер QR недоступен (${it.javaClass.simpleName}) — введите адрес и ключ вручную") }
    }

    /** A-11: снять оптимизацию батареи (системный диалог «Разрешить работу в фоне?»). */
    private fun requestIgnoreBattery() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }.onFailure { openAppSettings() }
    }

    private fun openAppSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            .onFailure { toast("Не удалось открыть настройки приложения") }
    }

    /** Android 17+: для ПК в домашней сети нужно разрешение «локальная сеть»; серверу в интернете — нет. */
    private fun withLocalNetwork(block: () -> Unit) {
        val server = io.github.maximiliandelesion.healthbridge.sync.SyncStore(this).mode == io.github.maximiliandelesion.healthbridge.sync.ConnMode.SERVER
        if (server || Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) {
            block()
            return
        }
        afterLocalNetwork = block
        localNetworkLauncher.launch(LOCAL_NETWORK)
    }

    private fun requestPermissions() {
        val perms = viewModel.state.value.permissionsToRequest
        if (perms.isEmpty()) return
        try {
            permissionsLauncher.launch(perms)
        } catch (_: ActivityNotFoundException) {
            toast("Не удалось открыть запрос разрешений Health Connect")
        }
    }

    private fun copyReport() {
        val text = clipboardReport(viewModel.state.value) ?: run {
            toast("Сведения ещё собираются, повторите через секунду")
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("HealthBridge: отчёт каталога", text))
        // На Android 13+ система сама показывает подтверждение копирования.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast("Отчёт каталога скопирован")
    }

    private fun copySdkReport() {
        val catalog = viewModel.state.value
        val report = sdkViewModel.state.value.toReport(catalog.appVersion, catalog.device, catalog.samsungHealth)
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("HealthBridge: отчёт SDK", SdkReportFormatter.toClipboardText(report)))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast("Отчёт SDK скопирован")
    }

    private fun openHealthConnectStore() {
        val env = viewModel.environment
        try {
            startActivity(env.hcInstallIntent())
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(env.hcInstallWebIntent()) }
                .onFailure { toast("Не удалось открыть Google Play") }
        }
    }

    private fun openHealthConnectSettings() {
        runCatching { startActivity(viewModel.environment.hcSettingsIntent()) }
            .onFailure { toast("Не удалось открыть настройки Health Connect") }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
