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
import io.github.maximiliandelesion.healthbridge.ui.CatalogScreen
import io.github.maximiliandelesion.healthbridge.ui.CatalogViewModel
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkHints
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkReportFormatter
import io.github.maximiliandelesion.healthbridge.ui.HealthBridgeTheme
import io.github.maximiliandelesion.healthbridge.ui.SdkProbeActions
import io.github.maximiliandelesion.healthbridge.ui.SdkProbeViewModel
import io.github.maximiliandelesion.healthbridge.ui.SyncActions
import io.github.maximiliandelesion.healthbridge.ui.SyncViewModel
import io.github.maximiliandelesion.healthbridge.ui.clipboardReport

class MainActivity : ComponentActivity() {
    private val viewModel: CatalogViewModel by viewModels()
    private val sdkViewModel: SdkProbeViewModel by viewModels()
    private val syncViewModel: SyncViewModel by viewModels()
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
            onSync = { withLocalNetwork { syncViewModel.sync(dryRun = false) } },
            onDryRun = { syncViewModel.sync(dryRun = true) },
            onReconcile = { withLocalNetwork { syncViewModel.sync(dryRun = false, forceReconcile = true) } },
            onForget = { syncViewModel.forget() },
            onReset = { syncViewModel.resetState() },
            onScanQr = { withLocalNetwork { scanQr() } },
            onAuto = { syncViewModel.setAuto(it) },
            onBattery = { requestIgnoreBattery() },
            onAppSettings = { openAppSettings() },
            onLocalNetwork = { withLocalNetwork { syncViewModel.refreshAuto() } },
            onReliable = { syncViewModel.setReliable(it); if (it) askNotifications(force = true) },
            onCopyBgLog = { copyBgLog() },
            onClearBgLog = { syncViewModel.clearBgLog() },
        )
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val sdkState by sdkViewModel.state.collectAsStateWithLifecycle()
            val syncState by syncViewModel.state.collectAsStateWithLifecycle()
            HealthBridgeTheme { CatalogScreen(state, actions, sdkState, sdkActions, syncState, syncActions) }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironment()
        syncViewModel.ensureBackground()
        syncViewModel.syncOnOpen()
        askNotifications(force = false)
    }

    private val notificationsLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        syncViewModel.refreshAuto()
    }

    /** Android 13+: без разрешения уведомление службы не видно (служба работает и так). Спрашиваем один раз. */
    private fun askNotifications(force: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val store = io.github.maximiliandelesion.healthbridge.sync.SyncStore(this)
        if (store.pc == null || !store.autoEnabled || !store.reliableEnabled) return
        if (!force && store.notificationsAsked) return
        store.notificationsAsked = true
        notificationsLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun copyBgLog() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("HealthBridge: журнал фона", syncViewModel.bgLogText()))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast("Журнал фона скопирован")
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

    private fun withLocalNetwork(block: () -> Unit) {
        if (Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) {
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
