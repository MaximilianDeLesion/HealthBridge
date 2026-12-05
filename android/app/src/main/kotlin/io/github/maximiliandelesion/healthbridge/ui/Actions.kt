package io.github.maximiliandelesion.healthbridge.ui

import io.github.maximiliandelesion.healthbridge.diag.StepAction
import io.github.maximiliandelesion.healthbridge.report.ReportFormatter

/** Действия экранов: что делает MainActivity по нажатию (сами экраны ничего не вызывают напрямую). */
class CatalogActions(
    val onRequestPermissions: () -> Unit,
    val onScan: () -> Unit,
    val onCopyReport: () -> Unit,
    val onInstallHealthConnect: () -> Unit,
    val onOpenHealthConnectSettings: () -> Unit,
)

class SdkProbeActions(
    val onConnect: () -> Unit,
    val onRequestPermissions: () -> Unit,
    val onResolve: () -> Unit,
    val onScan: () -> Unit,
    val onCopyReport: () -> Unit,
    val onOpenGuide: () -> Unit,
)

class SyncActions(
    val onHost: (String) -> Unit,
    val onPort: (String) -> Unit,
    val onKey: (String) -> Unit,
    val onDays: (String) -> Unit,
    val onCheck: () -> Unit,
    val onPair: () -> Unit,
    val onSendAttempts: (String) -> Unit,
    val onReconcile: () -> Unit,
    val onForget: () -> Unit,
    val onReset: () -> Unit,
    val onScanQr: () -> Unit,
    val onAuto: (Boolean) -> Unit,
    val onBattery: () -> Unit,
    val onAppSettings: () -> Unit,
    val onLocalNetwork: () -> Unit,
    val onReliable: (Boolean) -> Unit,
    /** S10: адрес сервера для ручного сопряжения, сопрячь, выбрать подключение, мобильный интернет, диалог смены. */
    val onServerUrl: (String) -> Unit = {},
    val onPairServer: () -> Unit = {},
    val onMode: (io.github.maximiliandelesion.healthbridge.sync.ConnMode) -> Unit = {},
    val onCellular: (Boolean) -> Unit = {},
    val onConfirmSwitch: () -> Unit = {},
    val onCancelSwitch: () -> Unit = {},
    /** 1.3.1: показывать статус подключения в шторке; открыть системные настройки канала службы. */
    val onStatusNotification: (Boolean) -> Unit = {},
    val onStatusChannelSettings: () -> Unit = {},
)

class DebugActions(
    val onCheck: () -> Unit,
    val onSync: () -> Unit,
    val onDryRun: () -> Unit,
    val onCopyReport: () -> Unit,
    val onStepAction: (StepAction) -> Unit,
    val onToggle: (Int) -> Unit,
    val onLogStep: (Int?) -> Unit,
    val onProblemsOnly: (Boolean) -> Unit,
    val onCopyLog: () -> Unit,
    val onSaveLog: () -> Unit,
    val onClearLog: () -> Unit,
    val onTogglePreview: () -> Unit,
)

/** Все состояния и действия приложения — то, что получает [HealthBridgeApp]. */
class AppModel(
    val catalog: CatalogUiState,
    val catalogActions: CatalogActions,
    val sdk: SdkProbeUiState,
    val sdkActions: SdkProbeActions,
    val sync: SyncUiState,
    val syncActions: SyncActions,
    val debug: DebugUiState,
    val debugActions: DebugActions,
    /** S8: заряд часов. */
    val watch: WatchUiState = WatchUiState(),
    val watchActions: WatchActions = WatchActions(),
)

/** Какое действие повторяет цепочку с шага [n] (D-3 «Повторить с этого шага»). */
fun retryActionFor(n: Int): StepAction = when (n) {
    1, 2, 3, 5, 6, 10 -> StepAction.CHECK_PC
    4, 7 -> StepAction.DRY_RUN
    else -> StepAction.SYNC
}

/** Текст для буфера обмена; null — сведения ещё не собраны. */
fun clipboardReport(state: CatalogUiState): String? = state.toReport()?.let(ReportFormatter::toClipboardText)
