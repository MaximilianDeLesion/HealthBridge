package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.sync.PcClient

class SyncActions(
    val onHost: (String) -> Unit,
    val onPort: (String) -> Unit,
    val onKey: (String) -> Unit,
    val onDays: (String) -> Unit,
    val onCheck: () -> Unit,
    val onPair: () -> Unit,
    val onSync: () -> Unit,
    val onDryRun: () -> Unit,
    val onReconcile: () -> Unit,
    val onForget: () -> Unit,
    val onReset: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncCard(state: SyncUiState, actions: SyncActions) {
    // Пока идёт синхронизация, экран не гаснет: фоновая работа — этап S4.
    val view = LocalView.current
    DisposableEffect(state.busy) {
        view.keepScreenOn = state.busy
        onDispose { view.keepScreenOn = false }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Отправка на ПК", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val paired = state.paired
            if (paired == null) {
                Text(
                    "На ПК: healthbridge receiver и healthbridge pair. Введите адрес, порт и ключ, которые он показал " +
                        "(или вставьте ссылку healthbridge://pair…), нажмите «Проверить ПК» и сверьте отпечаток.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = state.host, onValueChange = actions.onHost, singleLine = true, enabled = !state.busy,
                    label = { Text("Адрес ПК (IP) или ссылка") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = state.port, onValueChange = actions.onPort, singleLine = true, enabled = !state.busy,
                    label = { Text("Порт") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedTextField(
                    value = state.key, onValueChange = actions.onKey, singleLine = true, enabled = !state.busy,
                    label = { Text("Ключ сопряжения (8 символов)") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii),
                )
                state.checkedFp?.let { fp ->
                    Text(
                        if (state.fpFromLink) "Отпечаток из ссылки:" else "Отпечаток ПК — сверьте с тем, что напечатал healthbridge pair:",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(PcClient.groupFingerprint(fp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = actions.onCheck, enabled = !state.busy) { Text("Проверить ПК") }
                    Button(onClick = actions.onPair, enabled = !state.busy && state.checkedFp != null && state.key.length == 8) {
                        Text("Отпечаток совпал — сопрячь")
                    }
                }
            } else {
                Text("ПК: ${paired.name ?: "—"} (${paired.host}:${paired.port})", style = MaterialTheme.typography.bodyMedium)
                Text("Отпечаток: ${PcClient.groupFingerprint(paired.fp).take(39)}…", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                if (!state.sdkIncluded) {
                    Text(
                        "Эта сборка без Samsung Health Data SDK: уйдёт только то, что есть в Health Connect (без отрезков плавания и почти без сна).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = state.days, onValueChange = actions.onDays, singleLine = true, enabled = !state.busy,
                    label = { Text("Глубина первой загрузки, дней") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions.onSync, enabled = !state.busy) { Text("Синхронизировать сейчас") }
                    OutlinedButton(onClick = actions.onDryRun, enabled = !state.busy) { Text("Пробный прогон") }
                    OutlinedButton(onClick = actions.onReconcile, enabled = !state.busy) { Text("Сверить удаления") }
                    OutlinedButton(onClick = actions.onReset, enabled = !state.busy) { Text("Загрузить заново") }
                    OutlinedButton(onClick = actions.onForget, enabled = !state.busy) { Text("Забыть ПК") }
                }
            }
            state.progress?.let { p ->
                if (p.total > 0) LinearProgressIndicator(progress = { p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                p.title?.let { Text("${p.done + 1}/${p.total}: $it", style = MaterialTheme.typography.bodySmall) }
            }
            if (state.busy && state.progress == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            state.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
