package io.github.maximiliandelesion.healthbridge.ui.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.maximiliandelesion.healthbridge.diag.StepStatus

val CardShape = RoundedCornerShape(26.dp)

/**
 * Две колонки широкого экрана (раскрытый Fold): каждая прокручивается сама, чтобы короткая колонка
 * не уезжала вверх вместе с длинной. [top] — строка над колонками (кнопки), не прокручивается.
 */
class Panes(
    val left: @Composable ColumnScope.() -> Unit,
    val right: @Composable ColumnScope.() -> Unit,
    val top: (@Composable () -> Unit)? = null,
)
val TileShape = RoundedCornerShape(24.dp)

/**
 * Экран One UI: «тяжёлый» верх с крупным заголовком, под ним карточки; при прокрутке заголовок
 * уходит вверх, а сверху появляется строка с тем же названием.
 */
@Composable
fun HbScreen(
    title: String,
    subtitle: String?,
    wide: Boolean,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    heroAside: (@Composable () -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    panes: Panes? = null,
    content: LazyListScope.() -> Unit = {},
) {
    val c = Hb.colors
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    if (wide && panes != null) {
        PanesLayout(title, subtitle, modifier, top, actions, heroAside, panes)
        return
    }
    val collapsed by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 160 } }
    Box(modifier.fillMaxSize().background(c.bg)) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = top, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "hero") {
                Column {
                    Spacer(Modifier.height(56.dp))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = if (wide) 100.dp else 174.dp).padding(start = 12.dp, end = 4.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(title, style = HbType.hero, color = c.ink)
                            subtitle?.let { Text(it, style = HbType.body, color = c.sub) }
                        }
                        heroAside?.invoke()
                    }
                }
            }
            content()
        }
        // Верхняя строка: кнопки всегда, название — когда крупный заголовок ушёл вверх.
        Row(
            Modifier.fillMaxWidth().background(if (collapsed) c.bg else Color.Transparent).padding(top = top).height(56.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) { Icon(Sym.ArrowBack, contentDescription = "Назад", tint = c.ink) }
            } else {
                Spacer(Modifier.size(12.dp))
            }
            Box(Modifier.weight(1f)) {
                val shown by animateFloatAsState(if (collapsed) 1f else 0f, label = "title")
                Text(title, style = HbType.title, color = c.ink, maxLines = 1, modifier = Modifier.alpha(shown))
            }
            actions()
        }
    }
}

@Composable
private fun PanesLayout(
    title: String,
    subtitle: String?,
    modifier: Modifier,
    top: Dp,
    actions: @Composable RowScope.() -> Unit,
    heroAside: (@Composable () -> Unit)?,
    panes: Panes,
) {
    val c = Hb.colors
    Column(modifier.fillMaxSize().background(c.bg).padding(top = top)) {
        // Широкий экран: заголовок, кнопки и значки в одной строке — места по высоте мало.
        Row(
            Modifier.fillMaxWidth().padding(start = 26.dp, end = 10.dp, top = 28.dp, bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = HbType.hero, color = c.ink)
                subtitle?.let { Text(it, style = HbType.body, color = c.sub) }
            }
            heroAside?.invoke()
            Row(verticalAlignment = Alignment.CenterVertically) { actions() }
        }
        panes.top?.let { Box(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) { it() } }
        Row(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            listOf(panes.left, panes.right).forEach { pane ->
                LazyColumn(Modifier.weight(1f).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { pane() } }
                }
            }
        }
    }
}

/** Карточка со скруглением 26 dp. */
@Composable
fun HbCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(20.dp),
    color: Color = Hb.colors.card,
    spacing: Dp = 14.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth().clip(CardShape).background(color).padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

/** Карточка-список: строки с разделителями. */
@Composable
fun HbListCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(CardShape).background(Hb.colors.card).padding(horizontal = 20.dp, vertical = 4.dp), content = content)
}

@Composable
fun RowDivider() = HorizontalDivider(color = Hb.colors.line, thickness = 1.dp)

/** Строка списка One UI: значок, название, пояснение, справа значение или переключатель. */
@Composable
fun HbRow(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    value: String? = null,
    titleColor: Color = Hb.colors.ink,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Hb.colors
    Row(
        modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 60.dp).padding(vertical = 10.dp).alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = HbType.item, color = titleColor)
            subtitle?.let { Text(it, style = HbType.small, color = c.sub) }
        }
        value?.let { Text(it, style = HbType.body, color = c.accText, maxLines = 1) }
        trailing?.invoke()
    }
}

/** Круглый значок с белой иконкой на цветном фоне. */
@Composable
fun HbBadge(icon: ImageVector, color: Color, size: Dp = 40.dp, tint: Color = Color.White) {
    Box(Modifier.size(size).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.55f))
    }
}

@Composable
fun SoftBadge(icon: ImageVector, size: Dp = 40.dp) = HbBadge(icon, Hb.colors.accSoft, size, Hb.colors.accText)

@Composable
fun Chevron() = Icon(Sym.ChevronRight, contentDescription = null, tint = Hb.colors.mute)

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, aside: String? = null) {
    Row(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.Bottom) {
        Text(text, style = HbType.label, color = Hb.colors.sub, modifier = Modifier.weight(1f))
        aside?.let { Text(it, style = HbType.small, color = Hb.colors.sub) }
    }
}

enum class BtnKind { PRIMARY, TONAL, OUTLINE, DANGER }

/** Кнопка-«таблетка». */
@Composable
fun HbButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    kind: BtnKind = BtnKind.PRIMARY,
    enabled: Boolean = true,
    small: Boolean = false,
) {
    val c = Hb.colors
    val (bg, fg) = when (kind) {
        BtnKind.PRIMARY -> c.acc to c.accInk
        BtnKind.TONAL -> c.accSoft to c.accText
        BtnKind.OUTLINE -> Color.Transparent to c.accText
        BtnKind.DANGER -> Color.Transparent to c.err
    }
    val shape = RoundedCornerShape(50)
    Row(
        modifier.heightIn(min = if (small) 40.dp else 48.dp).clip(shape).background(bg)
            .then(if (kind == BtnKind.OUTLINE || kind == BtnKind.DANGER) Modifier.border(1.5.dp, c.line, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.42f)
            .padding(horizontal = if (small) 16.dp else 22.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        icon?.let { Icon(it, contentDescription = null, tint = fg, modifier = Modifier.size(if (small) 18.dp else 20.dp)) }
        Text(text, color = fg, fontSize = if (small) 14.5.sp else 15.5.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

/** Кнопки в строку с переносом. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ButtonFlow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
fun HbSwitch(checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val c = Hb.colors
    Switch(
        checked = checked, onCheckedChange = onChange, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White, checkedTrackColor = c.acc, checkedBorderColor = c.acc,
            uncheckedThumbColor = Color.White, uncheckedTrackColor = c.track, uncheckedBorderColor = c.track,
        ),
    )
}

/** Цвет, иконка и короткое название статуса шага цепочки. */
data class StatusLook(val color: Color, val soft: Color, val icon: ImageVector)

@Composable
fun look(s: StepStatus): StatusLook {
    val c = Hb.colors
    return when (s) {
        StepStatus.OK -> StatusLook(c.ok, c.okSoft, Sym.CheckCircle)
        StepStatus.WARN -> StatusLook(c.warn, c.warnSoft, Sym.Warning)
        StepStatus.ERROR -> StatusLook(c.err, c.errSoft, Sym.Error)
        StepStatus.RUNNING -> StatusLook(c.acc, c.accSoft, Sym.HourglassTop)
        StepStatus.SKIPPED -> StatusLook(c.mute, c.chip, Sym.Remove)
        StepStatus.WAITING -> StatusLook(c.mute, c.chip, Sym.RadioButtonUnchecked)
    }
}

/** Плашка статуса с мягким фоном. */
@Composable
fun StatusBanner(status: StepStatus, title: String, text: String?, modifier: Modifier = Modifier) {
    val l = look(status)
    Row(
        modifier.fillMaxWidth().clip(TileShape).background(l.soft).padding(horizontal = 18.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(l.icon, contentDescription = null, tint = l.color)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = HbType.item.copy(fontWeight = FontWeight.SemiBold), color = l.color)
            text?.let { Text(it, style = HbType.small, color = Hb.colors.ink) }
        }
    }
}

/** Маленькая метка статуса: «на связи», «подключено». */
@Composable
fun StatusPill(text: String, status: StepStatus) {
    val l = look(status)
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(l.soft).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(l.icon, contentDescription = null, tint = l.color, modifier = Modifier.size(16.dp))
        Text(text, color = l.color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Переключатель вкладок внутри экрана (сегменты One UI). */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val c = Hb.colors
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(c.chip).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEachIndexed { i, o ->
            val on = i == selected
            Box(
                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(if (on) c.card else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) { Text(o, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = if (on) c.ink else c.sub) }
        }
    }
}

/** Фильтр-«чип». */
@Composable
fun HbChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = Hb.colors
    Box(
        Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) c.acc else c.chip)
            .clickable(role = Role.Checkbox, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, fontSize = 14.sp, color = if (selected) c.accInk else c.ink, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) }
}

/** Поле ввода One UI: залитое, со скруглением, без подчёркивания. */
@Composable
fun HbField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    mono: Boolean = false,
    supporting: String? = null,
) {
    val c = Hb.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = HbType.small, color = c.sub, modifier = Modifier.padding(start = 4.dp))
        // BasicTextField: своё оформление One UI (залитое поле без подчёркивания).
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = true, enabled = enabled, keyboardOptions = keyboard,
            textStyle = TextStyle(fontSize = 16.sp, color = c.ink, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default),
            cursorBrush = SolidColor(c.acc),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(16.dp)).background(c.chip)
                        .alpha(if (enabled) 1f else 0.6f).padding(horizontal = 16.dp, vertical = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { inner() }
            },
        )
        supporting?.let { Text(it, style = HbType.small, color = c.sub, modifier = Modifier.padding(start = 4.dp)) }
    }
}

/** Полоса прогресса; [fraction] null — неопределённая. */
@Composable
fun HbProgress(fraction: Float?, modifier: Modifier = Modifier) {
    val c = Hb.colors
    val m = modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
    if (fraction == null) LinearProgressIndicator(modifier = m, color = c.acc, trackColor = c.chip)
    else LinearProgressIndicator(progress = { fraction }, modifier = m, color = c.acc, trackColor = c.chip, drawStopIndicator = {}, gapSize = 0.dp)
}

/** Блок «ключ — значение» на сером фоне внутри карточки. */
@Composable
fun KeyValueBox(rows: List<Pair<String, String>>) {
    val c = Hb.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.chip).padding(horizontal = 16.dp)) {
        rows.forEachIndexed { i, (k, v) ->
            if (i > 0) HorizontalDivider(color = c.line)
            Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(k, style = HbType.small, color = c.sub, modifier = Modifier.weight(1f).padding(end = 12.dp))
                Text(v, style = HbType.small, color = c.accText, textAlign = TextAlign.End, modifier = Modifier.widthIn(max = 220.dp))
            }
        }
    }
}

/** Небольшая плашка со статистикой: «Очередь — 0 пакетов». */
@Composable
fun StatBox(key: String, value: String, modifier: Modifier = Modifier) {
    val c = Hb.colors
    Column(modifier.clip(RoundedCornerShape(18.dp)).background(c.chip).padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(key, fontSize = 12.5.sp, color = c.sub, maxLines = 1)
        Text(value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.ink, maxLines = 2)
    }
}

/** Пояснение мелким шрифтом под карточками. */
@Composable
fun Note(text: String, modifier: Modifier = Modifier, color: Color = Hb.colors.sub) {
    Text(text, style = HbType.small, color = color, modifier = modifier.padding(horizontal = 10.dp))
}
