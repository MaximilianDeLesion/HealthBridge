package io.github.maximiliandelesion.healthbridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.TextStyle
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbType
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym

/** Вкладки нижней навигации (S9). */
enum class Tab(val title: String) {
    SUMMARY("Сводка"),
    SYNC("Синхронизация"),
    DEBUG("Отладка"),
    SETTINGS("Настройки");

    val icon: ImageVector
        get() = when (this) {
            SUMMARY -> Sym.SpaceDashboard
            SYNC -> Sym.Sync
            DEBUG -> Sym.Troubleshoot
            SETTINGS -> Sym.Settings
        }
}

/** Ширина, с которой экран раскладывается в две колонки и навигация уходит вбок (раскрытый Fold, планшет). */
val WIDE_FROM = 600.dp

/**
 * Оболочка приложения: на телефоне — нижняя навигация, на широком экране — боковая панель и две колонки.
 * Начальные значения нужны снимкам экранов (скриншот-тесты); в приложении — по умолчанию.
 */
@Composable
fun HealthBridgeApp(
    m: AppModel,
    startTab: Tab = Tab.SUMMARY,
    startSources: Boolean = false,
    startDebugTab: Int = 0,
    startConnection: Boolean = false,
) {
    var tab by rememberSaveable { mutableStateOf(startTab) }
    var sources by rememberSaveable { mutableStateOf(startSources) }
    var connection by rememberSaveable { mutableStateOf(startConnection) }
    var debugTab by rememberSaveable { mutableIntStateOf(startDebugTab) }

    // Пока идёт синхронизация с экрана, он не гаснет (первая загрузка бывает долгой).
    val view = LocalView.current
    DisposableEffect(m.sync.busy) {
        view.keepScreenOn = m.sync.busy
        onDispose { view.keepScreenOn = false }
    }
    val sub = tab == Tab.SETTINGS && (sources || connection)
    BackHandler(enabled = sub) { sources = false; connection = false }
    BackHandler(enabled = tab != Tab.SUMMARY && !sub) { tab = Tab.SUMMARY }

    val c = Hb.colors
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg)) {
        val wide = maxWidth >= WIDE_FROM
        val select: (Tab) -> Unit = { if (it == tab && it == Tab.SETTINGS) { sources = false; connection = false }; tab = it }
        val openSync = { tab = Tab.SYNC; connection = false }
        val content: @Composable () -> Unit = {
            when (tab) {
                Tab.SUMMARY -> SummaryScreen(m, wide, onOpenSync = { tab = Tab.SYNC }, onOpenTypes = { tab = Tab.SETTINGS; sources = true })
                Tab.SYNC -> SyncScreen(m.sync, m.syncActions, wide, m.debugActions.onCheck, m.debug.checking)
                Tab.DEBUG -> DebugScreen(m.debug, m.sync, m.debugActions, wide, debugTab) { debugTab = it }
                Tab.SETTINGS -> when {
                    connection && !wide -> ConnectionScreen(m, onBack = { connection = false }, onOpenSync = openSync)
                    sources && !wide -> SourcesScreen(m, onBack = { sources = false })
                    else -> SettingsScreen(
                        m, wide, onOpenSources = { sources = true; connection = false }, onOpenConnection = { connection = true; sources = false },
                        showConnection = connection, onOpenSync = openSync,
                    )
                }
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                NavRail(tab, select)
                VerticalDivider(color = c.line)
                Box(Modifier.weight(1f).fillMaxHeight().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))) { content() }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) { content() }
                HorizontalDivider(color = c.line)
                BottomBar(tab, select)
            }
        }
    }
    m.sync.pendingSwitch?.let { SwitchDialog(it, m.sync, m.syncActions) }
}

/** Смена подключения: что будет с очередью, отметками и историей (docs/PROTOCOL.md «Выбор подключения на телефоне»). */
@Composable
private fun SwitchDialog(p: PendingSwitch, sync: SyncUiState, a: SyncActions) {
    val to = if (p.to == ConnMode.SERVER) "сервер" else "ПК дома"
    val from = if (p.to == ConnMode.SERVER) "ПК" else "сервером"
    AlertDialog(
        onDismissRequest = a.onCancelSwitch,
        confirmButton = { TextButton(onClick = a.onConfirmSwitch) { Text("Сменить") } },
        dismissButton = { TextButton(onClick = a.onCancelSwitch) { Text("Отмена") } },
        title = { Text("Сменить подключение на «$to»?") },
        text = {
            Text(
                "Очередь на телефоне будет очищена" + (if (p.queued > 0) " (пакетов: ${p.queued})" else "") +
                    ", отметки чтения всех типов сброшены. Новое место получит данные за последние ${sync.days} дн. и сверку удалений; " +
                    "повтор не создаёт дублей. История старше переносится отдельно — копией базы ПК (healthbridge import-db). " +
                    (if (p.fromPaired) "Сопряжение с $from сохранится — вернуться можно в любой момент." else ""),
                style = HbType.body,
            )
        },
        containerColor = Hb.colors.card,
    )
}

@Composable
private fun NavItem(t: Tab, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Hb.colors
    Column(
        modifier.clickable(role = Role.Tab, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier.width(60.dp).height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (on) c.accSoft else c.nav),
            contentAlignment = Alignment.Center,
        ) { Icon(t.icon, contentDescription = null, tint = if (on) c.accText else c.sub, modifier = Modifier.size(24.dp)) }
        BasicText(
            t.title, maxLines = 1,
            style = TextStyle(
                fontSize = 12.sp, textAlign = TextAlign.Center,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) c.ink else c.sub,
            ),
            autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 12.sp, stepSize = 0.25.sp),
        )
    }
}

@Composable
private fun BottomBar(tab: Tab, onSelect: (Tab) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Hb.colors.nav).windowInsetsPadding(WindowInsets.navigationBars).padding(top = 6.dp, bottom = 10.dp, start = 4.dp, end = 4.dp),
    ) {
        Tab.entries.forEach { NavItem(it, it == tab, { onSelect(it) }, Modifier.weight(1f)) }
    }
}

@Composable
private fun NavRail(tab: Tab, onSelect: (Tab) -> Unit) {
    Column(
        Modifier.fillMaxHeight().width(100.dp).background(Hb.colors.nav).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
            .padding(top = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Tab.entries.forEach { NavItem(it, it == tab, { onSelect(it) }, Modifier.width(96.dp).padding(horizontal = 2.dp)) }
    }
}
