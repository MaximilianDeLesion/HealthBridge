package io.github.maximiliandelesion.healthbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.ui.theme.HealthBridgeTheme

/**
 * Экран «Зачем приложению доступ» — Health Connect открывает его из диалога разрешений
 * (Android 13−: ACTION_SHOW_PERMISSIONS_RATIONALE; Android 14+: VIEW_PERMISSION_USAGE).
 */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HealthBridgeTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Как HealthBridge использует данные", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "HealthBridge только читает данные Health Connect и ничего в них не записывает. " +
                                "На этапе проверки приложение считает, сколько записей каждого типа есть и за какой период, " +
                                "чтобы понять, какие данные Samsung Health доступны на этом телефоне."
                        )
                        Text(
                            "В следующих версиях данные будут передаваться только на ваш компьютер внутри домашней Wi-Fi сети. " +
                                "Облачных серверов нет. Отчёт каталога не содержит значений здоровья."
                        )
                        Text(
                            "Чтение в фоне нужно, чтобы позже синхронизировать данные без открытия приложения; " +
                                "чтение истории старше 30 дней — чтобы перенести на компьютер прошлые записи."
                        )
                        Text("Исходный код: github.com/MaximilianDeLesion/HealthBridge", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { finish() }) { Text("Понятно") }
                    }
                }
            }
        }
    }
}
