package io.github.maximiliandelesion.healthbridge

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.maximiliandelesion.healthbridge.ui.CatalogActions
import io.github.maximiliandelesion.healthbridge.ui.CatalogScreen
import io.github.maximiliandelesion.healthbridge.ui.CatalogViewModel
import io.github.maximiliandelesion.healthbridge.ui.HealthBridgeTheme
import io.github.maximiliandelesion.healthbridge.ui.clipboardReport

class MainActivity : ComponentActivity() {
    private val viewModel: CatalogViewModel by viewModels()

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
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            HealthBridgeTheme { CatalogScreen(state, actions) }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironment()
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
}
