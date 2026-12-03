package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.sync.Outbox
import io.github.maximiliandelesion.healthbridge.sync.PcClient
import io.github.maximiliandelesion.healthbridge.ui.theme.BtnKind
import io.github.maximiliandelesion.healthbridge.ui.theme.ButtonFlow
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbButton
import io.github.maximiliandelesion.healthbridge.ui.theme.HbCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbField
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
import io.github.maximiliandelesion.healthbridge.ui.theme.StatusPill
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym

/** «Синхронизация»: сопряжение с ПК, автоматика, фон, очередь и редкие действия (бывшие «Отправка на ПК» и «Автоматически»). */
@Composable
fun SyncScreen(sync: SyncUiState, actions: SyncActions, wide: Boolean, onCheckPc: () -> Unit, checking: Boolean) {
    HbScreen(
        title = "Синхронизация",
        subtitle = when {
            sync.isServer && sync.connected -> "Подключение «Сервер»: телефон сопряжён"
            sync.isServer -> "Подключение «Сервер»: телефон ещё не сопряжён"
            sync.connected -> "Телефон сопряжён с ПК"
            else -> "Телефон ещё не сопряжён с ПК"
        },
        wide = wide,
        panes = if (!sync.connected) Panes(
            left = { QrCard(sync, actions); MessageCard(sync); Busy(sync) },
            right = { if (sync.isServer) ServerManualCard(sync, actions) else ManualCard(sync, actions) },
        ) else Panes(
            left = { PeerCard(sync, onCheckPc, checking); MessageCard(sync); Busy(sync); QueueSection(sync); ActionsSection(sync, actions) },
            right = { AutoSection(sync, actions); BackgroundSection(sync, actions) },
        ),
    ) {
        if (!sync.connected) {
            item(key = "qr") { QrCard(sync, actions) }
            item(key = "msg") { MessageCard(sync) }
            item(key = "busy") { Busy(sync) }
            item(key = "manual") { if (sync.isServer) ServerManualCard(sync, actions) else ManualCard(sync, actions) }
            return@HbScreen
        }
        run {
            item(key = "pc") { PeerCard(sync, onCheckPc, checking) }
            item(key = "msg") { MessageCard(sync) }
            item(key = "busy") { Busy(sync) }
            item(key = "auto") { AutoSection(sync, actions) }
            item(key = "bg") { BackgroundSection(sync, actions) }
            item(key = "queue") { QueueSection(sync) }
            item(key = "actions") { ActionsSection(sync, actions) }
        }
    }
}

@Composable
private fun Busy(sync: SyncUiState) {
    if (!sync.busy) return
    HbCard(spacing = 8.dp) {
        val p = sync.progress
        HbProgress(if (p != null && p.total > 0) p.done.toFloat() / p.total else null)
        Text(p?.title?.let { if (p.total > 0) "${p.done + 1}/${p.total}: $it" else it } ?: "Идёт работа…", style = HbType.small, color = Hb.colors.sub)
    }
}

@Composable
private fun QrCard(sync: SyncUiState, actions: SyncActions) {
    val c = Hb.colors
    HbCard(spacing = 16.dp, padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 22.dp, vertical = 26.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SoftBadge(Sym.QrCodeScanner, size = 96.dp) }
        Text(if (sync.isServer) "Сопрягите телефон с сервером" else "Сопрягите телефон с ПК",
            style = HbType.title.copy(fontSize = 21.sp), color = c.ink, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            (if (sync.isServer) listOf(
                "В терминале сервера (по SSH): healthbridge pair — он покажет QR-код",
                "Нажмите кнопку ниже и наведите камеру на QR-код",
                "Сопряжение и первая загрузка пройдут сами, в любой сети",
            ) else listOf(
                "На ПК: значок HealthBridge в трее → «Сопрячь телефон…» (или команда healthbridge pair)",
                "Нажмите кнопку ниже и наведите камеру на QR-код",
                "Сопряжение и первая загрузка пройдут сами",
            )).forEachIndexed { i, t ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(c.chip), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.ink)
                    }
                    Text(t, style = HbType.body, color = c.ink)
                }
            }
        }
        HbButton(if (sync.isServer) "Сканировать QR-код сервера" else "Сканировать QR-код ПК", actions.onScanQr, Modifier.fillMaxWidth(),
            icon = Sym.QrCodeScanner, enabled = !sync.busy)
        Text("Подключение «${sync.mode.titleRu}». Сменить — Настройки → Подключение; QR-код другого подключения тоже подойдёт.",
            style = HbType.small, color = c.sub, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }
}

/** Ручное сопряжение с сервером: адрес https://… и ключ. Отпечаток не сверяется — сертификат проверяет система. */
@Composable
private fun ServerManualCard(sync: SyncUiState, actions: SyncActions) {
    val c = Hb.colors
    HbCard {
        Text("Ввести вручную", style = HbType.item, color = c.ink)
        Text(
            "Если сканер недоступен: введите адрес сервера и ключ, которые напечатал healthbridge pair (или вставьте ссылку " +
                "healthbridge://pair…). Сертификат сервера проверяет система — сверять отпечаток не нужно.",
            style = HbType.small, color = c.sub,
        )
        HbField(sync.serverUrl, actions.onServerUrl, "Адрес сервера: https://…", enabled = !sync.busy, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
        HbField(
            sync.key, actions.onKey, "Ключ, 8 символов", enabled = !sync.busy, mono = true,
            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii),
        )
        HbButton(
            "Сопрячь с сервером", actions.onPairServer, Modifier.fillMaxWidth(), icon = Sym.Link,
            enabled = !sync.busy && sync.serverUrl.isNotBlank() && sync.key.length == 8,
        )
    }
}

@Composable
private fun ManualCard(sync: SyncUiState, actions: SyncActions) {
    val c = Hb.colors
    HbCard {
        Text("Ввести вручную", style = HbType.item, color = c.ink)
        Text(
            "Если сканер недоступен: введите адрес, порт и ключ, которые показал ПК (или вставьте ссылку healthbridge://pair…), " +
                "нажмите «Проверить ПК» и сверьте отпечаток.",
            style = HbType.small, color = c.sub,
        )
        HbField(sync.host, actions.onHost, "Адрес ПК (IP) или ссылка", enabled = !sync.busy, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HbField(sync.port, actions.onPort, "Порт", Modifier.weight(1f), enabled = !sync.busy, keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
            HbField(
                sync.key, actions.onKey, "Ключ, 8 символов", Modifier.weight(1.6f), enabled = !sync.busy, mono = true,
                keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii),
            )
        }
        HbButton("Проверить ПК", actions.onCheck, Modifier.fillMaxWidth(), icon = Sym.Lan, kind = BtnKind.OUTLINE, enabled = !sync.busy)
        sync.checkedFp?.let { fp ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.accSoft).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    if (sync.fpFromLink) "Отпечаток из ссылки:" else "Отпечаток ПК — сверьте с тем, что напечатал healthbridge pair:",
                    style = HbType.small.copy(fontWeight = FontWeight.SemiBold), color = c.accText,
                )
                Text(PcClient.groupFingerprint(fp), fontFamily = FontFamily.Monospace, style = HbType.small, color = c.ink)
            }
        }
        HbButton(
            "Отпечаток совпал — сопрячь", actions.onPair, Modifier.fillMaxWidth(), icon = Sym.Link,
            enabled = !sync.busy && sync.checkedFp != null && sync.key.length == 8,
        )
    }
}

/** Сопряжённое активное подключение: сервер или ПК. */
@Composable
private fun PeerCard(sync: SyncUiState, onCheck: () -> Unit, checking: Boolean) {
    if (sync.isServer) ServerCard(sync, onCheck, checking) else PcCard(sync, onCheck, checking)
}

@Composable
private fun ServerCard(sync: SyncUiState, onCheck: () -> Unit, checking: Boolean) {
    val c = Hb.colors
    val srv = sync.server ?: return
    HbCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            SoftBadge(Sym.Cloud, size = 56.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(srv.name ?: srv.host, style = HbType.title.copy(fontSize = 19.sp), color = c.ink)
                Text(srv.url, style = HbType.small, color = c.sub)
            }
            StatusPill("сопряжён", StepStatus.OK)
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.chip).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("Сертификат и сеть", fontSize = 12.5.sp, color = c.sub)
            Text(
                "Проверяет система (Let's Encrypt) · " + if (sync.cellularAllowed) "Wi‑Fi и мобильный интернет" else "только Wi‑Fi без тарификации",
                style = HbType.small, color = c.ink,
            )
        }
        if (!sync.sdkIncluded) {
            Text(
                "Эта сборка без Samsung Health Data SDK: уйдёт только то, что есть в Health Connect (без отрезков плавания и почти без сна).",
                style = HbType.small, color = c.err,
            )
        }
        HbButton("Проверить сервер", onCheck, Modifier.fillMaxWidth(), icon = Sym.Cloud, kind = BtnKind.TONAL, enabled = !sync.busy && !checking)
    }
}

@Composable
private fun PcCard(sync: SyncUiState, onCheckPc: () -> Unit, checking: Boolean) {
    val c = Hb.colors
    val p = sync.paired ?: return
    HbCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            SoftBadge(Sym.Computer, size = 56.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(p.name ?: "—", style = HbType.title.copy(fontSize = 19.sp), color = c.ink)
                Text("${p.host}:${p.port}", style = HbType.small, color = c.sub)
            }
            StatusPill("сопряжён", StepStatus.OK)
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.chip).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text("Отпечаток ПК", fontSize = 12.5.sp, color = c.sub)
            Text(PcClient.groupFingerprint(p.fp).take(39) + "…", fontFamily = FontFamily.Monospace, style = HbType.small, color = c.ink)
        }
        if (!sync.sdkIncluded) {
            Text(
                "Эта сборка без Samsung Health Data SDK: уйдёт только то, что есть в Health Connect (без отрезков плавания и почти без сна).",
                style = HbType.small, color = c.err,
            )
        }
        HbButton("Проверить ПК", onCheckPc, Modifier.fillMaxWidth(), icon = Sym.Lan, kind = BtnKind.TONAL, enabled = !sync.busy && !checking)
    }
}

/** Автосинхронизация (A-10, A-11, A-17): переключатели и итог фоновых попыток. */
@Composable
private fun AutoSection(sync: SyncUiState, actions: SyncActions) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionLabel("Автоматически")
        HbListCard {
            HbRow(
                "Отправлять автоматически",
                if (sync.isServer) "При появлении сети и каждые 15 минут, в любой сети" + (if (sync.cellularAllowed) "" else " без тарификации") + ", без открытия приложения"
                else "При подключении к Wi‑Fi и каждые 15 минут в домашней сети, без открытия приложения",
                trailing = { HbSwitch(sync.autoEnabled, actions.onAuto) },
            )
            if (sync.autoEnabled) {
                RowDivider()
                HbRow(
                    "Надёжно в фоне",
                    (if (sync.isServer) "Служба с уведомлением «HealthBridge: связь с сервером» сама замечает появление сети"
                    else "Служба с уведомлением «HealthBridge: связь с ПК» сама замечает домашний Wi‑Fi") +
                        if (sync.reliableEnabled) (if (sync.serviceRunning) ". Сейчас работает" else ". Сейчас не запущена") else "",
                    trailing = { HbSwitch(sync.reliableEnabled, actions.onReliable) },
                )
                RowDivider()
                HbRow("Последняя фоновая попытка", sync.autoStatus ?: "ещё не было")
                RowDivider()
                HbRow(if (sync.isServer) "Событие «сеть появилась»" else "Событие «Wi‑Fi подключён»", value = sync.wifiEventAt ?: "ещё не приходило")
                RowDivider()
                HbRow("Следующая проверка", value = sync.nextCheckAt ?: "—")
            }
        }
    }
}

/** Фон и доступ: батарея и локальная сеть — без них Samsung может не дать отправить данные. */
@Composable
private fun BackgroundSection(sync: SyncUiState, actions: SyncActions) {
    val c = Hb.colors
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionLabel("Фон и доступ")
        HbListCard {
            if (sync.isServer) {
                HbRow("Сеть", "Серверу доступ к локальной сети не нужен — подходит любая сеть с интернетом",
                    leading = { Icon(Sym.CheckCircle, null, tint = c.ok) })
            } else if (sync.localNetworkOk) {
                HbRow("Доступ к локальной сети", "Разрешён", leading = { Icon(Sym.CheckCircle, null, tint = c.ok) })
            } else {
                HbRow("Нет доступа к локальной сети", "Без него телефон не найдёт ПК.", titleColor = c.err, leading = { Icon(Sym.Error, null, tint = c.err) })
                HbButton("Разрешить доступ к сети", actions.onLocalNetwork, Modifier.padding(bottom = 14.dp), kind = BtnKind.TONAL, small = true)
            }
            if (sync.autoEnabled) {
                RowDivider()
                if (!sync.batteryOk) {
                    HbRow(
                        "Samsung усыпляет приложения в фоне",
                        "Тогда данные не уйдут, пока HealthBridge не открыт. Нажмите «Разрешить работу в фоне», затем в настройках " +
                            "приложения: Батарея → «Без ограничений». И проверьте: Настройки → Батарея → Ограничения фоновой работы — " +
                            "HealthBridge не должен быть в «Спящих» и «Глубоко спящих» приложениях.",
                        titleColor = c.err, leading = { Icon(Sym.Error, null, tint = c.err) },
                    )
                    ButtonFlow(Modifier.padding(bottom = 14.dp)) {
                        HbButton("Разрешить работу в фоне", actions.onBattery, small = true)
                        HbButton("Настройки приложения", actions.onAppSettings, kind = BtnKind.OUTLINE, small = true)
                    }
                } else {
                    HbRow(
                        "Оптимизация батареи снята",
                        "На Samsung проверьте ещё: Настройки → Батарея → Ограничения фоновой работы — HealthBridge не в «Спящих» и «Глубоко спящих».",
                        leading = { Icon(Sym.CheckCircle, null, tint = c.ok) },
                    )
                }
            }
        }
    }
}

@Composable
private fun QueueSection(sync: SyncUiState) {
    val c = Hb.colors
    val full = sync.pendingBytes >= Outbox.MAX_BYTES
    val near = sync.pendingBytes >= Outbox.WARN_BYTES
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionLabel("Очередь на телефоне")
        HbCard(spacing = 10.dp) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Пакетов: ${sync.pending}", style = HbType.item, color = c.ink, modifier = Modifier.weight(1f))
                Text("${ChainBuilder.kb(sync.pendingBytes)} из 200 МБ", style = HbType.small, color = c.sub)
            }
            HbProgress((sync.pendingBytes.toFloat() / Outbox.MAX_BYTES).coerceIn(0.01f, 1f))
            Text(
                when {
                    full -> "Очередь заполнена: новые данные не читаются, пока она не уйдёт (они не потеряны — остаются в Samsung Health)."
                    near -> if (sync.isServer) "Очередь почти заполнена — сервер давно не отвечает." else "Очередь почти заполнена — включите ПК."
                    sync.pending > 0 -> if (sync.isServer) "Уйдут, когда сервер ответит." else "Уйдут, когда ПК будет доступен."
                    else -> if (sync.isServer) "Если сервер или сеть недоступны, пакеты ждут здесь и уйдут сами." else "Если ПК недоступен, пакеты ждут здесь и уйдут сами."
                },
                style = HbType.small, color = if (near) c.err else c.sub,
            )
            if (sync.failCount > 0) {
                Text(
                    (if (sync.isServer) "Сервер" else "ПК") + " не отвечал попыток подряд: ${sync.failCount}. Следующая проверка по расписанию: ${sync.nextRetryAt ?: "—"} " +
                        (if (sync.isServer) "(при появлении сети и кнопкой — сразу)" else "(при подключении к Wi‑Fi и кнопкой — сразу)") + ". Журнал — во вкладке «Отладка».",
                    style = HbType.small, color = c.warn,
                )
            }
        }
    }
}

@Composable
private fun ActionsSection(sync: SyncUiState, actions: SyncActions) {
    val c = Hb.colors
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionLabel("Действия")
        HbListCard {
            HbRow(
                "Сверить удаления", "Скрыть " + (if (sync.isServer) "на сервере" else "на ПК") + " то, что удалено в Samsung Health", leading = { Icon(Sym.Rule, null, tint = c.acc) },
                titleColor = c.accText, onClick = actions.onReconcile, enabled = !sync.busy,
            )
            RowDivider()
            HbRow(
                "Загрузить заново", "Следующая синхронизация загрузит всё за ${sync.days} дн.", leading = { Icon(Sym.RestartAlt, null, tint = c.acc) },
                titleColor = c.accText, onClick = actions.onReset, enabled = !sync.busy,
            )
            RowDivider()
            HbRow(
                if (sync.isServer) "Забыть сервер" else "Забыть ПК",
                (if (sync.isServer) "Сопряжение с ПК не стирается. Потом отзовите телефон и на сервере" else "Потом отзовите телефон и на ПК") + ": healthbridge revoke",
                leading = { Icon(Sym.LinkOff, null, tint = c.err) },
                titleColor = c.err, onClick = actions.onForget, enabled = !sync.busy,
            )
        }
    }
}
