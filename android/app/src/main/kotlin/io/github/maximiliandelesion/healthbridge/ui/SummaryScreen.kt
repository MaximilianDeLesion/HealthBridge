package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.maximiliandelesion.healthbridge.diag.Banner
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.ui.theme.DataStyles
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbBadge
import io.github.maximiliandelesion.healthbridge.ui.theme.HbButton
import io.github.maximiliandelesion.healthbridge.ui.theme.HbCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbListCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbProgress
import io.github.maximiliandelesion.healthbridge.ui.theme.HbRow
import io.github.maximiliandelesion.healthbridge.ui.theme.HbScreen
import io.github.maximiliandelesion.healthbridge.ui.theme.Panes
import io.github.maximiliandelesion.healthbridge.ui.theme.HbSwitch
import io.github.maximiliandelesion.healthbridge.ui.theme.HbType
import io.github.maximiliandelesion.healthbridge.ui.theme.RowDivider
import io.github.maximiliandelesion.healthbridge.ui.theme.SectionLabel
import io.github.maximiliandelesion.healthbridge.ui.theme.SoftBadge
import io.github.maximiliandelesion.healthbridge.ui.theme.StatBox
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym
import io.github.maximiliandelesion.healthbridge.ui.theme.TileShape
import io.github.maximiliandelesion.healthbridge.ui.theme.Chevron
import io.github.maximiliandelesion.healthbridge.ui.theme.look

/** «Сводка»: работает ли связь с сервером или ПК и что ушло при последней синхронизации (только счётчики). */
@Composable
fun SummaryScreen(m: AppModel, wide: Boolean, onOpenSync: () -> Unit, onOpenTypes: () -> Unit) {
    val sync = m.sync
    val pcName = sync.peerName
    val where = if (sync.isServer) "сервер" else "ПК"
    HbScreen(
        title = "Сводка",
        subtitle = if (pcName != null && sync.connected) "Данные Samsung Health уходят на $where «$pcName»"
        else if (sync.isServer) "Телефон ещё не сопряжён с сервером" else "Телефон ещё не сопряжён с ПК",
        wide = wide,
        heroAside = if (wide && sync.connected) {
            { HbButton("Синхронизировать сейчас", m.debugActions.onSync, icon = Sym.Sync, enabled = !sync.busy && !m.debug.checking) }
        } else null,
        panes = Panes(
            left = {
                StatusCard(m, onOpenSync, withButton = !sync.connected)
                MessageCard(sync)
                WatchCard(m.watch, m.watchActions)
                AutoCard(m, onOpenSync)
                SummaryText(sync.summary)
            },
            right = {
                Tiles(m.debug.lastSync, columns = 2)
                TypesRow(m, onOpenTypes)
            },
        ),
    ) {
        run {
            item(key = "status") { StatusCard(m, onOpenSync, withButton = true) }
            item(key = "message") { MessageCard(sync) }
            item(key = "watch") { WatchCard(m.watch, m.watchActions) }
            item(key = "tiles") { Tiles(m.debug.lastSync, columns = 2) }
            item(key = "rows") {
                HbListCard {
                    TypesRowContent(m, onOpenTypes)
                    if (sync.autoEnabled && sync.connected) {
                        RowDivider()
                        HbRow(
                            "Следующая проверка", if (sync.isServer) "Автоматически, в любой сети" else "Автоматически, в домашней сети Wi‑Fi",
                            leading = { SoftBadge(Sym.Schedule) }, value = sync.nextCheckAt ?: "—",
                        )
                    }
                }
            }
            item(key = "summaryText") { SummaryText(sync.summary) }
        }
    }
}

@Composable
private fun StatusCard(m: AppModel, onOpenSync: () -> Unit, withButton: Boolean) {
    val c = Hb.colors
    val sync = m.sync
    val debug = m.debug
    val busy = sync.busy || debug.checking
    val banner = when {
        sync.busy -> Banner(StepStatus.RUNNING, "Идёт синхронизация…")
        debug.checking -> Banner(StepStatus.RUNNING, if (sync.isServer) "Проверяю сервер…" else "Проверяю ПК…")
        else -> debug.banner ?: Banner(StepStatus.WAITING, "Собираю состояние…")
    }
    val headline = when (banner.status) {
        StepStatus.OK -> "Всё работает"
        StepStatus.WARN -> "Работает, есть замечание"
        StepStatus.ERROR -> "Нужно внимание"
        StepStatus.RUNNING -> "Идёт работа"
        else -> if (!sync.connected) (if (sync.isServer) "Сервер не сопряжён" else "ПК не сопряжён") else "Ещё не проверялось"
    }
    val l = look(banner.status)
    HbCard(spacing = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HbBadge(
                when (banner.status) {
                    StepStatus.OK -> Sym.Check
                    StepStatus.WARN -> Sym.Warning
                    StepStatus.ERROR -> Sym.Error
                    StepStatus.RUNNING -> Sym.Sync
                    else -> Sym.Link
                },
                l.color, size = 56.dp, tint = c.card,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(headline, style = HbType.title.copy(fontSize = 21.sp), color = c.ink)
                Text(statusLine(banner), style = HbType.small, color = c.sub)
            }
        }
        banner.text?.let { Text(it, style = HbType.small, color = c.ink) }
        val wifiOk = debug.steps.firstOrNull { it.n == 1 }?.status == StepStatus.OK
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatBox("Очередь", "${sync.pending} ${plural(sync.pending, "пакет", "пакета", "пакетов")}", Modifier.weight(1f))
            StatBox(if (sync.isServer) "Сеть" else "Wi‑Fi", if (debug.steps.isEmpty()) "—" else if (wifiOk) "есть" else "нет", Modifier.weight(1f))
            StatBox(
                "Служба",
                when {
                    !sync.autoEnabled || !sync.reliableEnabled -> "выключена"
                    sync.serviceRunning -> "работает"
                    else -> "не запущена"
                },
                Modifier.weight(1f),
            )
        }
        if (busy) {
            val p = sync.progress
            HbProgress(if (p != null && p.total > 0) p.done.toFloat() / p.total else null)
            p?.title?.let { Text(if (p.total > 0) "${p.done + 1}/${p.total}: $it" else it, style = HbType.small, color = c.sub) }
        }
        if (withButton) {
            if (sync.connected) {
                HbButton("Синхронизировать сейчас", m.debugActions.onSync, Modifier.fillMaxWidth(), icon = Sym.Sync, enabled = !busy)
            } else {
                HbButton(if (sync.isServer) "Сопрячь с сервером" else "Сопрячь с ПК", onOpenSync, Modifier.fillMaxWidth(), icon = Sym.QrCodeScanner)
            }
        }
    }
}

/** Сообщение последнего действия («ПК найден…», «Сопряжено…», ошибка). */
@Composable
fun MessageCard(sync: SyncUiState) {
    val msg = sync.message ?: return
    val c = Hb.colors
    Row(
        Modifier.fillMaxWidth().clip(TileShape).background(c.accSoft).padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Sym.Info, contentDescription = null, tint = c.accText)
        Text(msg, style = HbType.body, color = c.ink)
    }
}

@Composable
private fun Tiles(last: LastSync?, columns: Int) {
    val c = Hb.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel("Последняя синхронизация по типам", aside = last?.let { ChainBuilder.fmtMs(it.atMs) })
        val shown = last?.types.orEmpty().filter { it.records > 0 || it.points > 0 || it.error != null }
        if (shown.isEmpty()) {
            HbCard {
                Text(
                    if (last == null) "Синхронизации ещё не было."
                    else "Новых данных не было: всё уже " + (if (last.toServer) "на сервере." else "на ПК."),
                    style = HbType.body, color = c.sub,
                )
            }
            return@Column
        }
        shown.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { t -> Tile(t, last?.toServer == true, Modifier.weight(1f)) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Tile(t: TypeCount, toServer: Boolean, modifier: Modifier) {
    val c = Hb.colors
    val s = DataStyles.forKey(t.key)
    val (num, unit) = if (t.records > 0) t.records to plural(t.records, "запись", "записи", "записей")
    else t.points to plural(t.points, "точка", "точки", "точек")
    Column(
        modifier.clip(TileShape).background(c.card).heightIn(min = 128.dp).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HbBadge(s.icon, s.color, size = 34.dp)
            Text(t.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.ink, maxLines = 2)
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(group(num), style = HbType.num, color = c.ink)
            Text(unit, style = HbType.small, color = c.sub, modifier = Modifier.padding(bottom = 3.dp))
        }
        Text(
            when {
                t.error != null -> "не прочитано: ${t.error}"
                t.records > 0 && t.points > 0 -> "и точек ${group(t.points)}"
                else -> if (toServer) "отправлено на сервер" else "отправлено на ПК"
            },
            fontSize = 12.5.sp, color = if (t.error != null) c.err else c.sub, maxLines = 2,
        )
    }
}

@Composable
private fun TypesRow(m: AppModel, onOpenTypes: () -> Unit) {
    HbListCard { TypesRowContent(m, onOpenTypes) }
}

@Composable
private fun TypesRowContent(m: AppModel, onOpenTypes: () -> Unit) {
    val sdkTypes = m.sdk.connection?.granted?.size
    val hcTypes = m.catalog.types?.count { it.status == io.github.maximiliandelesion.healthbridge.report.TypeStatus.HAS_DATA }
    HbRow(
        "Все типы данных",
        listOfNotNull(
            if (m.sdk.included) "Samsung Health: " + (sdkTypes?.let { "$it ${plural(it, "тип", "типа", "типов")}" } ?: "не подключено") else "без Samsung Health Data SDK",
            hcTypes?.let { "Health Connect: с данными $it" },
        ).joinToString(" · "),
        leading = { SoftBadge(Sym.Dataset) }, onClick = onOpenTypes, trailing = { Chevron() },
    )
}

/** На широком экране: ПК и переключатели автоматики рядом со сводкой. */
@Composable
private fun AutoCard(m: AppModel, onOpenSync: () -> Unit) {
    val s = m.sync
    if (!s.connected) return
    val srv = s.server
    val p = s.paired
    HbListCard {
        if (s.isServer && srv != null) HbRow(srv.name ?: srv.host, srv.url, leading = { SoftBadge(Sym.Cloud) }, onClick = onOpenSync, trailing = { Chevron() })
        else if (p != null) HbRow(p.name ?: p.host, "${p.host}:${p.port}", leading = { SoftBadge(Sym.Computer) }, onClick = onOpenSync, trailing = { Chevron() })
        RowDivider()
        HbRow("Отправлять автоматически", if (s.isServer) "При появлении сети и каждые 15 минут" else "При подключении к Wi‑Fi и каждые 15 минут",
            trailing = { HbSwitch(s.autoEnabled, m.syncActions.onAuto) })
        if (s.autoEnabled) {
            RowDivider()
            HbRow(
                "Надёжно в фоне", if (!s.reliableEnabled) "Выключено" else if (s.serviceRunning) "Служба работает" else "Служба не запущена",
                trailing = { HbSwitch(s.reliableEnabled, m.syncActions.onReliable) },
            )
            RowDivider()
            HbRow("Следующая проверка", value = s.nextCheckAt ?: "—")
        }
    }
}

/** Полный итог последней синхронизации (текст, как раньше), по нажатию. */
@Composable
private fun SummaryText(summary: String?) {
    summary ?: return
    var open by rememberSaveable { mutableStateOf(false) }
    val c = Hb.colors
    HbListCard {
        HbRow(
            "Итог последней синхронизации", if (open) null else "Подробно: принято, повторы, очередь",
            leading = { SoftBadge(Sym.Info) }, onClick = { open = !open },
            trailing = { Icon(if (open) Sym.ExpandLess else Sym.ExpandMore, contentDescription = null, tint = c.mute) },
        )
        if (open) Text(summary, style = HbType.small, color = c.ink, modifier = Modifier.padding(bottom = 16.dp))
    }
}

/** Строка под заголовком статуса без повтора заголовка: «Шаг 2. Разрешения: …», «Последняя синхронизация …». */
fun statusLine(b: Banner): String {
    val t = b.title
    val rest = when (b.status) {
        StepStatus.WARN -> t.substringAfter(" — ", t)
        StepStatus.OK -> t.substringAfter(": ", t)
        else -> t
    }
    return rest.replaceFirstChar { it.uppercase() }
}

/** 1 запись, 2 записи, 5 записей. */
fun plural(n: Int, one: String, few: String, many: String): String {
    val m10 = n % 10
    val m100 = n % 100
    return when {
        m10 == 1 && m100 != 11 -> one
        m10 in 2..4 && m100 !in 12..14 -> few
        else -> many
    }
}

/** 1440 → «1 440». */
fun group(n: Int): String = n.toString().reversed().chunked(3).joinToString(" ").reversed()
