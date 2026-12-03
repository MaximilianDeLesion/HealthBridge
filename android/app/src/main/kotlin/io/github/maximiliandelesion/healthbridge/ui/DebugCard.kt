package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.diag.Banner
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.ChainStep
import io.github.maximiliandelesion.healthbridge.diag.StepAction
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.work.BgLog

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

/** Какое действие повторяет цепочку с шага [n] (D-3 «Повторить с этого шага»). */
fun retryActionFor(n: Int): StepAction = when (n) {
    1, 2, 3, 5, 6, 10 -> StepAction.CHECK_PC
    4, 7 -> StepAction.DRY_RUN
    else -> StepAction.SYNC
}

private val Green = Color(0xFF2E7D32)
private val Amber = Color(0xFFB26A00)

@Composable
private fun statusColor(s: StepStatus): Color = when (s) {
    StepStatus.OK -> Green
    StepStatus.WARN -> Amber
    StepStatus.ERROR -> MaterialTheme.colorScheme.error
    StepStatus.RUNNING -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Экран отладки на главном экране: плашка D-1, кнопки D-3, 10 шагов, содержимое пакета (D-4), журнал D-2. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DebugCard(state: DebugUiState, sync: SyncUiState, actions: DebugActions) {
    val busy = sync.busy || state.checking
    val busyStep = when {
        state.checking -> 5
        !sync.busy -> null
        sync.progress == null || sync.progress.title == SyncRunner.STEP_LOCATE -> 5
        else -> 4
    }
    val steps = ChainBuilder.applyBusy(state.steps, busyStep)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Цепочка телефон → ПК → Claude", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            BannerBox(if (busy) Banner(StepStatus.RUNNING, "Идёт проверка цепочки…") else state.banner)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onCheck, enabled = !busy && sync.paired != null) { Text("Проверить ПК") }
                Button(onClick = actions.onSync, enabled = !busy && sync.paired != null) { Text("Синхронизировать сейчас") }
                OutlinedButton(onClick = actions.onDryRun, enabled = !busy) { Text("Пробный прогон") }
                OutlinedButton(onClick = actions.onCopyReport) { Text("Скопировать отчёт отладки") }
            }
            Text(
                "«Пробный прогон» проходит всю цепочку: читает данные, собирает пакеты, ПК проверяет их и ничего не сохраняет. " +
                    "В отчёте нет значений здоровья — только статусы, коды и счётчики.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (busy) {
                val p = sync.progress
                if (p != null && p.total > 0) LinearProgressIndicator(progress = { p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                p?.title?.let { Text(if (p.total > 0) "${p.done + 1}/${p.total}: $it" else it, style = MaterialTheme.typography.bodySmall) }
            }
            HorizontalDivider()
            steps.forEach { StepRow(it, it.n in state.expanded || it.status == StepStatus.ERROR || it.status == StepStatus.WARN, busy, actions) }
            if (state.preview.isNotEmpty()) {
                HorizontalDivider()
                TextButton(onClick = actions.onTogglePreview) {
                    Text(if (state.previewShown) "Скрыть содержимое пакета" else "Показать содержимое пакета пробного прогона (данные здоровья)")
                }
                if (state.previewShown) {
                    Text("Первые записи (только на этом экране — в журнал и отчёт не попадают):", style = MaterialTheme.typography.bodySmall)
                    state.preview.forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            }
            HorizontalDivider()
            LogSection(state, actions)
        }
    }
}

@Composable
private fun BannerBox(b: Banner?) {
    val banner = b ?: Banner(StepStatus.WAITING, "Собираю состояние…")
    val bg = when (banner.status) {
        StepStatus.OK -> Color(0x1A2E7D32)
        StepStatus.WARN -> Color(0x1FB26A00)
        StepStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Card(colors = CardDefaults.cardColors(containerColor = bg), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${banner.status.mark}  ${banner.title}", fontWeight = FontWeight.SemiBold, color = statusColor(banner.status))
            banner.text?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepRow(s: ChainStep, open: Boolean, busy: Boolean, actions: DebugActions) {
    Column(Modifier.fillMaxWidth().clickable { actions.onToggle(s.n) }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.status.mark, color = statusColor(s.status), fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
            Text("${s.n}. ${s.title}", fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(s.status.titleRu + (s.atMs?.let { " · " + ChainBuilder.fmtMs(it) } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = statusColor(s.status))
        }
        if (open) {
            if (s.detail.isNotBlank()) Text(s.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 22.dp))
            s.problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = statusColor(s.status), modifier = Modifier.padding(start = 22.dp)) }
            s.hint?.let { Text("Что сделать: $it", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 22.dp)) }
            if (s.status == StepStatus.ERROR || s.status == StepStatus.WARN) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 22.dp)) {
                    s.action?.let { a -> OutlinedButton(onClick = { actions.onStepAction(a) }, enabled = !busy) { Text(a.titleRu) } }
                    val retry = retryActionFor(s.n)
                    if (retry != s.action) TextButton(onClick = { actions.onStepAction(retry) }, enabled = !busy) { Text("Повторить с этого шага") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogSection(state: DebugUiState, actions: DebugActions) {
    Text("Журнал событий (новые сверху)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = !state.logProblemsOnly, onClick = { actions.onProblemsOnly(false) }, label = { Text("Все") })
        FilterChip(selected = state.logProblemsOnly, onClick = { actions.onProblemsOnly(true) }, label = { Text("Замечания и ошибки") })
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = state.logStep == null, onClick = { actions.onLogStep(null) }, label = { Text("Все шаги") })
        for (n in 1..10) FilterChip(selected = state.logStep == n, onClick = { actions.onLogStep(n) }, label = { Text("$n") })
    }
    if (state.log.isEmpty()) Text("пусто", style = MaterialTheme.typography.bodySmall)
    state.log.forEach { l ->
        val color = when (l.level) {
            BgLog.Level.E -> MaterialTheme.colorScheme.error
            BgLog.Level.W -> Amber
            BgLog.Level.I -> MaterialTheme.colorScheme.onSurface
        }
        Text(
            "${l.time} ${l.step?.let { "ш$it " } ?: ""}${l.source}: ${l.text}",
            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = color,
        )
    }
    if (state.logTotal > state.log.size) Text("…ещё ${state.logTotal - state.log.size} — в «Скопировать» и «Сохранить в файл»", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = actions.onCopyLog) { Text("Скопировать журнал") }
        OutlinedButton(onClick = actions.onSaveLog) { Text("Сохранить в файл") }
        TextButton(onClick = actions.onClearLog) { Text("Очистить") }
    }
}
