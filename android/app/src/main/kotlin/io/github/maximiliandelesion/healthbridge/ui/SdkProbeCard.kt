package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkConnectionStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkHints
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkReportFormatter
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkTypeStatus

class SdkProbeActions(
    val onConnect: () -> Unit,
    val onRequestPermissions: () -> Unit,
    val onResolve: () -> Unit,
    val onScan: () -> Unit,
    val onCopyReport: () -> Unit,
    val onOpenGuide: () -> Unit,
)

/** Карточка «Samsung Health Data SDK»: версия Samsung Health и проба SDK. */
@Composable
fun SdkProbeCard(sh: SamsungHealthInfo?, state: SdkProbeUiState, actions: SdkProbeActions) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Samsung Health Data SDK — проба", style = MaterialTheme.typography.titleMedium)
            if (sh != null) {
                if (sh.installed) {
                    Text("Samsung Health ${sh.versionName} (нужна ≥ ${sh.dataSdkMinVersion}: " +
                        when (sh.meetsDataSdkMinVersion) { true -> "подходит"; false -> "слишком старая"; null -> "?" } + ")")
                } else {
                    Text("Samsung Health не установлен")
                }
            }
            if (!state.included) {
                Text("Эта сборка без Samsung Health Data SDK.")
                Text(
                    "Без SDK доступно только то, что Samsung Health передаёт в Health Connect (без отрезков плавания, " +
                        "почти без сна и восстановления). Для полного набора данных соберите приложение сами: " +
                        "библиотеку SDK Samsung распространять не разрешает, поэтому её нет в готовых сборках.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = actions.onOpenGuide) { Text("Инструкция: сборка с SDK") }
                return@Column
            }
            Text("SDK ${state.sdkVersion ?: "?"} · только чтение", style = MaterialTheme.typography.bodySmall)
            if (state.connection?.status != SdkConnectionStatus.CONNECTED) {
                Text(
                    "Нужен режим разработчика Samsung Health: ${SdkHints.DEVELOPER_MODE_STEPS}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            state.connection?.let { c ->
                Text("Подключение: ${c.status.titleRu}" + (c.error?.let { " — $it" } ?: ""))
                c.errorMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (c.status == SdkConnectionStatus.CONNECTED) {
                    Text("Разрешения на чтение: ${c.granted.size} из ${c.granted.size + c.missing.size}")
                }
            }
            (SdkHints.forConnection(state.connection) ?: SdkHints.forScan(state.scan))?.let {
                Text(it, color = MaterialTheme.colorScheme.tertiary)
            }

            val p = state.progress
            if (p != null) {
                Text(if (p.currentTitle != null) "Тип ${p.done + 1} из ${p.total}: ${p.currentTitle}" else "Подготовка…")
                LinearProgressIndicator(
                    progress = { if (p.total > 0) p.done.toFloat() / p.total else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = actions.onConnect, enabled = !state.busy) { Text("Подключить") }
                Button(onClick = actions.onRequestPermissions, enabled = !state.busy) { Text("Разрешения SDK") }
                if (state.connection?.resolvable == true) {
                    OutlinedButton(onClick = actions.onResolve, enabled = !state.busy) { Text("Исправить") }
                }
                Button(onClick = actions.onScan, enabled = !state.busy) {
                    Text(if (state.scan == null) "Запустить пробу" else "Повторить пробу")
                }
                OutlinedButton(onClick = actions.onCopyReport, enabled = !state.busy) { Text("Скопировать отчёт SDK") }
                OutlinedButton(onClick = actions.onOpenGuide) { Text("Инструкция") }
            }

            state.scan?.let { scan ->
                Text(
                    "Есть данные: ${scan.types.count { it.status == SdkTypeStatus.HAS_DATA }} из ${scan.types.size} типов",
                    style = MaterialTheme.typography.titleSmall,
                )
                scan.types.forEach { Text(SdkReportFormatter.typeLine(it), style = MaterialTheme.typography.bodySmall) }
                if (scan.sports.isNotEmpty()) {
                    Text("Тренировки по видам спорта", style = MaterialTheme.typography.titleSmall)
                    scan.sports.forEach { Text(SdkReportFormatter.sportLine(it), style = MaterialTheme.typography.bodySmall) }
                }
            }
            Text(
                "В отчёте SDK нет значений здоровья: только типы, счётчики, даты и названия полей.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
