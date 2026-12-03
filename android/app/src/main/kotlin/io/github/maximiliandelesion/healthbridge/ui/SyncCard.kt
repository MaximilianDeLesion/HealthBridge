package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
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
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncCard(state: SyncUiState, actions: SyncActions) {
    // Пока идёт синхронизация с экрана, он не гаснет (первая загрузка бывает долгой).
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
                    "На ПК: в меню иконки HealthBridge в трее — «Сопрячь телефон…» (или команда healthbridge pair). " +
                        "Наведите камеру на QR-код — сопряжение и первая загрузка пройдут сами.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = actions.onScanQr, enabled = !state.busy) { Text("Сканировать QR-код ПК") }
                Text(
                    "Запасной путь: введите адрес, порт и ключ, которые показал ПК (или вставьте ссылку healthbridge://pair…), " +
                        "нажмите «Проверить ПК» и сверьте отпечаток.",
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
                OutlinedTextField(
                    value = state.sendAttempts, onValueChange = actions.onSendAttempts, singleLine = true, enabled = !state.busy,
                    label = { Text("Попыток отправки пакета подряд (1–10)") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = { Text("Между попытками пауза 2, 4, 8… с. Если ПК не ответил — следующая проверка через 15, 30, 60 мин.") },
                )
                Text("«Синхронизировать сейчас» и «Пробный прогон» — в карточке «Цепочка» вверху.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = actions.onReconcile, enabled = !state.busy) { Text("Сверить удаления") }
                    OutlinedButton(onClick = actions.onReset, enabled = !state.busy) { Text("Загрузить заново") }
                    OutlinedButton(onClick = actions.onForget, enabled = !state.busy) { Text("Забыть ПК") }
                }
                AutoSection(state, actions)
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

/** Автосинхронизация (A-10, A-11, A-17): переключатель, итог фоновой попытки, очередь, подсказки. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutoSection(state: SyncUiState, actions: SyncActions) {
    Text("Автоматически", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Отправлять при подключении к Wi-Fi и каждые 15 минут в домашней сети, без открытия приложения",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
        )
        Switch(checked = state.autoEnabled, onCheckedChange = actions.onAuto)
    }
    if (state.autoEnabled) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Синхронизировать в фоне надёжно: служба с уведомлением «HealthBridge: связь с ПК» сама замечает " +
                    "домашний Wi-Fi" + if (state.reliableEnabled) (if (state.serviceRunning) " — работает" else " — не запущена") else "",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
            )
            Switch(checked = state.reliableEnabled, onCheckedChange = actions.onReliable)
        }
    }
    if (state.autoEnabled) {
        Text("Последняя фоновая попытка: ${state.autoStatus ?: "ещё не было"}", style = MaterialTheme.typography.bodySmall)
        Text(
            "Событие «Wi-Fi подключён»: ${state.wifiEventAt ?: "ещё не приходило"}; следующая проверка: ${state.nextCheckAt ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (state.pending > 0) {
        val full = state.pendingBytes >= io.github.maximiliandelesion.healthbridge.sync.Outbox.MAX_BYTES
        val near = state.pendingBytes >= io.github.maximiliandelesion.healthbridge.sync.Outbox.WARN_BYTES
        Text(
            "В очереди на телефоне пакетов: ${state.pending} (${io.github.maximiliandelesion.healthbridge.diag.ChainBuilder.kb(state.pendingBytes)} из 200 МБ) — уйдут, когда ПК будет доступен." +
                when {
                    full -> " Очередь заполнена: новые данные не читаются, пока она не уйдёт (они не потеряны — остаются в Samsung Health)."
                    near -> " Очередь почти заполнена — включите ПК."
                    else -> ""
                },
            style = MaterialTheme.typography.bodySmall,
            color = if (near) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
    if (state.failCount > 0) {
        Text(
            "ПК не отвечал попыток подряд: ${state.failCount}. Следующая проверка по расписанию: ${state.nextRetryAt ?: "—"} " +
                "(при подключении к Wi-Fi и кнопкой — сразу). Журнал — в карточке «Цепочка».",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (!state.localNetworkOk) {
        Text(
            "Нет доступа к локальной сети — без него телефон не найдёт ПК.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
        OutlinedButton(onClick = actions.onLocalNetwork) { Text("Разрешить доступ к сети") }
    }
    if (state.autoEnabled && !state.batteryOk) {
        Text(
            "Samsung усыпляет приложения в фоне — тогда данные не уйдут, пока HealthBridge не открыт. " +
                "Нажмите «Разрешить работу в фоне», затем в настройках приложения: Батарея → «Без ограничений». " +
                "И проверьте: Настройки → Батарея → Ограничения фоновой работы — HealthBridge не должен быть " +
                "в «Спящих» и «Глубоко спящих» приложениях.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = actions.onBattery) { Text("Разрешить работу в фоне") }
            OutlinedButton(onClick = actions.onAppSettings) { Text("Настройки приложения") }
        }
    } else if (state.autoEnabled) {
        Text(
            "Оптимизация батареи снята. На Samsung проверьте ещё: Настройки → Батарея → Ограничения фоновой работы — " +
                "HealthBridge не в «Спящих» и «Глубоко спящих».",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
