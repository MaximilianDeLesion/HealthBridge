package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.maximiliandelesion.healthbridge.diag.Banner
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.ChainStep
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.ui.theme.BtnKind
import io.github.maximiliandelesion.healthbridge.ui.theme.ButtonFlow
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbButton
import io.github.maximiliandelesion.healthbridge.ui.theme.HbCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbChip
import io.github.maximiliandelesion.healthbridge.ui.theme.HbListCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbProgress
import io.github.maximiliandelesion.healthbridge.ui.theme.HbRow
import io.github.maximiliandelesion.healthbridge.ui.theme.HbScreen
import io.github.maximiliandelesion.healthbridge.ui.theme.HbType
import io.github.maximiliandelesion.healthbridge.ui.theme.Note
import io.github.maximiliandelesion.healthbridge.ui.theme.RowDivider
import io.github.maximiliandelesion.healthbridge.ui.theme.Segmented
import io.github.maximiliandelesion.healthbridge.ui.theme.StatusBanner
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym
import io.github.maximiliandelesion.healthbridge.ui.theme.look
import io.github.maximiliandelesion.healthbridge.work.BgLog

/**
 * «Отладка» (ТЗ, раздел 7): плашка D-1, кнопки D-3, 10 шагов, содержимое пакета (D-4), журнал D-2.
 * На телефоне цепочка и журнал — две вкладки, на широком экране — рядом.
 */
@Composable
fun DebugScreen(state: DebugUiState, sync: SyncUiState, actions: DebugActions, wide: Boolean, tab: Int, onTab: (Int) -> Unit) {
    val busy = sync.busy || state.checking
    val busyStep = when {
        state.checking -> 5
        !sync.busy -> null
        sync.progress == null || sync.progress.title == SyncRunner.STEP_LOCATE -> 5
        else -> 4
    }
    val steps = ChainBuilder.applyBusy(state.steps, busyStep)
    HbScreen(
        title = "Отладка",
        subtitle = if (wide || tab == 0) "Цепочка телефон → ПК → Claude" else "Журнал событий, новые сверху",
        wide = wide,
        actions = {
            IconButton(onClick = actions.onCopyReport) { Icon(Sym.ContentCopy, contentDescription = "Скопировать отчёт отладки", tint = Hb.colors.ink) }
        },
    ) {
        if (wide) {
            item(key = "buttons") { ChainButtons(state, sync, actions, busy, compact = true) }
            item(key = "panes") {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        ChainPart(state, sync, steps, actions, busy, withButtons = false)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Журнал", style = HbType.title, color = Hb.colors.ink, modifier = Modifier.padding(start = 8.dp, top = 4.dp))
                        LogPart(state, actions)
                    }
                }
            }
        } else {
            item(key = "seg") { Segmented(listOf("Цепочка", "Журнал"), tab, onTab) }
            item(key = if (tab == 0) "chain" else "log") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (tab == 0) ChainPart(state, sync, steps, actions, busy, withButtons = true) else LogPart(state, actions)
                }
            }
        }
    }
}

@Composable
private fun ChainButtons(state: DebugUiState, sync: SyncUiState, actions: DebugActions, busy: Boolean, compact: Boolean) {
    val paired = sync.paired != null
    if (compact) {
        ButtonFlow {
            HbButton("Синхронизировать", actions.onSync, icon = Sym.Sync, enabled = !busy && paired)
            HbButton("Проверить ПК", actions.onCheck, icon = Sym.Lan, kind = BtnKind.TONAL, enabled = !busy && paired)
            HbButton("Пробный прогон", actions.onDryRun, icon = Sym.Science, kind = BtnKind.TONAL, enabled = !busy)
            HbButton("Отчёт", actions.onCopyReport, icon = Sym.ContentCopy, kind = BtnKind.OUTLINE)
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HbButton("Проверить ПК", actions.onCheck, Modifier.weight(1f), kind = BtnKind.TONAL, enabled = !busy && paired)
            HbButton("Синхронизировать", actions.onSync, Modifier.weight(1f), enabled = !busy && paired)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HbButton("Пробный прогон", actions.onDryRun, Modifier.weight(1f), kind = BtnKind.TONAL, enabled = !busy)
            HbButton("Отчёт", actions.onCopyReport, Modifier.weight(1f), kind = BtnKind.TONAL)
        }
    }
}

@Composable
private fun ChainPart(state: DebugUiState, sync: SyncUiState, steps: List<ChainStep>, actions: DebugActions, busy: Boolean, withButtons: Boolean) {
    val b = if (busy) Banner(StepStatus.RUNNING, "Идёт проверка цепочки…") else state.banner ?: Banner(StepStatus.WAITING, "Собираю состояние…")
    StatusBanner(b.status, b.title, b.text)
    if (withButtons) ChainButtons(state, sync, actions, busy, compact = false)
    Note(
        "«Пробный прогон» проходит всю цепочку: читает данные, собирает пакеты, ПК проверяет их и ничего не сохраняет. " +
            "В отчёте нет значений здоровья — только статусы, коды и счётчики.",
    )
    if (busy) {
        HbCard(spacing = 8.dp) {
            val p = sync.progress
            HbProgress(if (p != null && p.total > 0) p.done.toFloat() / p.total else null)
            p?.title?.let { Text(if (p.total > 0) "${p.done + 1}/${p.total}: $it" else it, style = HbType.small, color = Hb.colors.sub) }
        }
    }
    HbListCard {
        steps.forEachIndexed { i, s ->
            if (i > 0) RowDivider()
            StepRow(s, s.n in state.expanded || s.status == StepStatus.ERROR || s.status == StepStatus.WARN, busy, actions)
        }
    }
    if (state.preview.isNotEmpty()) {
        val c = Hb.colors
        HbListCard {
            HbRow(
                if (state.previewShown) "Скрыть содержимое пакета" else "Содержимое пакета пробного прогона",
                "Данные здоровья, только на этом экране: в журнал и отчёт не попадают",
                leading = { Icon(Sym.Package2, null, tint = c.acc) },
                onClick = actions.onTogglePreview,
                trailing = { Icon(if (state.previewShown) Sym.ExpandLess else Sym.ExpandMore, null, tint = c.mute) },
            )
            if (state.previewShown) {
                Column(Modifier.padding(bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Первые записи:", style = HbType.small, color = c.sub)
                    state.preview.forEach { Text(it, style = HbType.small, fontFamily = FontFamily.Monospace, color = c.ink) }
                }
            }
        }
    }
}

@Composable
private fun StepRow(s: ChainStep, open: Boolean, busy: Boolean, actions: DebugActions) {
    val c = Hb.colors
    val l = look(s.status)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { actions.onToggle(s.n) }.padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(l.icon, contentDescription = s.status.titleRu, tint = l.color)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Text("${s.n}. ${s.title}", style = HbType.item.copy(fontSize = 15.5.sp), color = c.ink, modifier = Modifier.weight(1f))
                Text(s.status.titleRu + (s.atMs?.let { " · " + ChainBuilder.fmtMs(it) } ?: ""), style = HbType.small, color = l.color, maxLines = 1)
            }
            if (open) {
                if (s.detail.isNotBlank()) Text(s.detail, style = HbType.small, color = c.sub)
                s.problem?.let { Text(it, style = HbType.small, color = l.color) }
                s.hint?.let { Text("Что сделать: $it", style = HbType.small, color = c.ink) }
                if (s.status == StepStatus.ERROR || s.status == StepStatus.WARN) {
                    ButtonFlow {
                        s.action?.let { a -> HbButton(a.titleRu, { actions.onStepAction(a) }, enabled = !busy, small = true) }
                        val retry = retryActionFor(s.n)
                        if (retry != s.action) HbButton("Повторить с этого шага", { actions.onStepAction(retry) }, kind = BtnKind.OUTLINE, enabled = !busy, small = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogPart(state: DebugUiState, actions: DebugActions) {
    val c = Hb.colors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HbChip("Все", !state.logProblemsOnly) { actions.onProblemsOnly(false) }
        HbChip("Замечания и ошибки", state.logProblemsOnly) { actions.onProblemsOnly(true) }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        HbChip("Все шаги", state.logStep == null) { actions.onLogStep(null) }
        for (n in 1..10) HbChip("$n", state.logStep == n) { actions.onLogStep(n) }
    }
    HbListCard {
        if (state.log.isEmpty()) Text("Пусто", style = HbType.body, color = c.sub, modifier = Modifier.padding(vertical = 16.dp))
        state.log.forEachIndexed { i, l ->
            if (i > 0) RowDivider()
            val color = when (l.level) {
                BgLog.Level.E -> c.err
                BgLog.Level.W -> c.warn
                BgLog.Level.I -> c.ink
            }
            Text(
                "${l.time} ${l.step?.let { "ш$it " } ?: ""}${l.source}: ${l.text}",
                fontSize = 12.5.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace, color = color,
                fontWeight = if (l.level == BgLog.Level.I) FontWeight.Normal else FontWeight.Medium,
                modifier = Modifier.padding(vertical = 9.dp),
            )
        }
    }
    if (state.logTotal > state.log.size) Note("…ещё ${state.logTotal - state.log.size} — в «Копия» и «В файл»")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        HbButton("Копия", actions.onCopyLog, Modifier.weight(1f), kind = BtnKind.TONAL, small = true)
        HbButton("В файл", actions.onSaveLog, Modifier.weight(1f), kind = BtnKind.TONAL, small = true)
        HbButton("Очистить", actions.onClearLog, Modifier.weight(1f), kind = BtnKind.DANGER, small = true)
    }
}
