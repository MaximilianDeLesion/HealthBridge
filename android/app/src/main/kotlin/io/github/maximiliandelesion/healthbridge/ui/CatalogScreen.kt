package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.report.Category
import io.github.maximiliandelesion.healthbridge.report.HcStatus
import io.github.maximiliandelesion.healthbridge.report.ReportFormatter
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import io.github.maximiliandelesion.healthbridge.report.TypeStatus

class CatalogActions(
    val onRequestPermissions: () -> Unit,
    val onScan: () -> Unit,
    val onCopyReport: () -> Unit,
    val onInstallHealthConnect: () -> Unit,
    val onOpenHealthConnectSettings: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CatalogScreen(state: CatalogUiState, actions: CatalogActions) {
    Scaffold(topBar = { TopAppBar(title = { Text("Каталог данных") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { DeviceCard(state) }
            item { HealthConnectCard(state, actions) }
            item { SamsungHealthCard(state.samsungHealth) }
            item { ScanCard(state, actions) }
            val types = state.types
            if (types != null) {
                for (category in Category.entries) {
                    val inCategory = types.filter { it.category == category }
                    if (inCategory.isEmpty()) continue
                    item(key = "h_${category.name}") {
                        Text(category.titleRu, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                    }
                    items(inCategory, key = { it.id }) { t ->
                        Column {
                            Text("${t.status.mark} ${t.title}${if (t.expected) "*" else ""}", fontWeight = FontWeight.Medium)
                            val line = when (t.status) {
                                TypeStatus.HAS_DATA -> buildString {
                                    append("${t.records}${if (t.truncated) "+" else ""} зап.")
                                    if (t.firstDate != null) append(" · ${t.firstDate} … ${t.lastDate}")
                                    if (t.origins.isNotEmpty()) append(" · " + t.origins.keys.joinToString())
                                }
                                TypeStatus.ERROR -> "ошибка чтения: ${t.error}"
                                else -> t.status.titleRu
                            }
                            Text(line, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Text(
                        "* — тип из ожидаемого списка ТЗ. Даты — UTC.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun DeviceCard(state: CatalogUiState) {
    val d = state.device ?: return
    SectionCard("Устройство") {
        Text("${d.manufacturer} ${d.model}")
        Text("Android ${d.androidRelease} (API ${d.sdkInt})")
        Text("HealthBridge ${state.appVersion}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun HealthConnectCard(state: CatalogUiState, actions: CatalogActions) {
    val hc = state.healthConnect ?: return
    SectionCard("Health Connect") {
        Text("Статус: ${hc.status.titleRu}")
        hc.packages.forEach { (pkg, ver) -> Text("$pkg $ver", style = MaterialTheme.typography.bodySmall) }
        when (hc.status) {
            HcStatus.NOT_INSTALLED -> Button(onClick = actions.onInstallHealthConnect) { Text("Установить Health Connect") }
            HcStatus.UPDATE_REQUIRED -> Button(onClick = actions.onInstallHealthConnect) { Text("Обновить Health Connect") }
            HcStatus.AVAILABLE -> {
                Text("Чтение в фоне: ${grant(hc.backgroundReadGranted)}")
                Text("История старше 30 дней: ${grant(hc.historyReadGranted)}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions.onRequestPermissions, enabled = state.permissionsToRequest.isNotEmpty()) {
                        Text("Выдать разрешения")
                    }
                    OutlinedButton(onClick = actions.onOpenHealthConnectSettings) { Text("Настройки") }
                }
            }
        }
    }
}

private fun grant(v: Boolean?) = when (v) {
    true -> "разрешено"
    false -> "не разрешено"
    null -> "функция недоступна"
}

@Composable
private fun SamsungHealthCard(sh: SamsungHealthInfo?) {
    sh ?: return
    SectionCard("Samsung Health Data SDK") {
        if (sh.installed) {
            Text("Samsung Health установлен: ${sh.versionName} (код ${sh.versionCode})")
            if (sh.enabled == false) Text("Приложение отключено в настройках")
            Text(
                "Для Data SDK нужна версия ≥ ${sh.dataSdkMinVersion}: " + when (sh.meetsDataSdkMinVersion) {
                    true -> "подходит"
                    false -> "слишком старая"
                    null -> "не удалось сравнить"
                }
            )
        } else {
            Text("Samsung Health не установлен")
        }
        Text(
            "Сам SDK пока не проверяется: для этого нужна библиотека Samsung и режим разработчика в Samsung Health.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ScanCard(state: CatalogUiState, actions: CatalogActions) {
    SectionCard("Каталог") {
        val p = state.progress
        if (p != null) {
            Text(if (p.currentTitle != null) "Тип ${p.done + 1} из ${p.total}: ${p.currentTitle}" else "Подготовка…")
            LinearProgressIndicator(
                progress = { if (p.total > 0) p.done.toFloat() / p.total else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            state.types?.let { types ->
                Text("Есть данные: ${types.count { it.status == TypeStatus.HAS_DATA }} из ${types.size} типов")
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = actions.onScan,
                enabled = !state.scanning && state.healthConnect?.status == HcStatus.AVAILABLE,
            ) { Text(if (state.types == null) "Построить каталог" else "Обновить") }
            OutlinedButton(onClick = actions.onCopyReport, enabled = !state.scanning && state.device != null) {
                Text("Скопировать отчёт каталога")
            }
        }
        Text(
            "В отчёте нет значений здоровья: только модель устройства, версии, статусы типов, число записей и даты.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Текст для буфера обмена; null — сведения ещё не собраны. */
fun clipboardReport(state: CatalogUiState): String? = state.toReport()?.let(ReportFormatter::toClipboardText)
