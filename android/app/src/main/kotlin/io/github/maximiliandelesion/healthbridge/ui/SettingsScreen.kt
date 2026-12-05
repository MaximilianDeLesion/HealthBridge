package io.github.maximiliandelesion.healthbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.report.Category
import io.github.maximiliandelesion.healthbridge.report.HcStatus
import io.github.maximiliandelesion.healthbridge.report.TypeStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkConnectionStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkHints
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkReportFormatter
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkTypeStatus
import io.github.maximiliandelesion.healthbridge.ui.theme.BtnKind
import io.github.maximiliandelesion.healthbridge.ui.theme.ButtonFlow
import io.github.maximiliandelesion.healthbridge.ui.theme.Chevron
import io.github.maximiliandelesion.healthbridge.ui.theme.DataStyles
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbBadge
import io.github.maximiliandelesion.healthbridge.ui.theme.HbButton
import io.github.maximiliandelesion.healthbridge.ui.theme.HbCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbField
import io.github.maximiliandelesion.healthbridge.ui.theme.HbListCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbProgress
import io.github.maximiliandelesion.healthbridge.ui.theme.HbRow
import io.github.maximiliandelesion.healthbridge.ui.theme.HbSwitch
import io.github.maximiliandelesion.healthbridge.sync.PcClient
import io.github.maximiliandelesion.healthbridge.ui.theme.HbScreen
import io.github.maximiliandelesion.healthbridge.ui.theme.Panes
import io.github.maximiliandelesion.healthbridge.ui.theme.HbType
import io.github.maximiliandelesion.healthbridge.ui.theme.KeyValueBox
import io.github.maximiliandelesion.healthbridge.ui.theme.Note
import io.github.maximiliandelesion.healthbridge.ui.theme.RowDivider
import io.github.maximiliandelesion.healthbridge.ui.theme.SectionLabel
import io.github.maximiliandelesion.healthbridge.ui.theme.StatusPill
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym

private val Grey = androidx.compose.ui.graphics.Color(0xFF6B6E78)

/**
 * «Настройки»: подключение, источники данных, параметры отправки, сведения о приложении. На широком экране справа —
 * источники данных или, если выбрано [showConnection], подключение.
 */
@Composable
fun SettingsScreen(
    m: AppModel,
    wide: Boolean,
    onOpenSources: () -> Unit,
    onOpenConnection: () -> Unit = {},
    showConnection: Boolean = false,
    onOpenSync: () -> Unit = {},
) {
    var edit by rememberSaveable { mutableStateOf<String?>(null) }
    HbScreen(
        title = "Настройки", subtitle = "Подключение, источники данных и параметры отправки", wide = wide,
        panes = Panes(
            left = { SettingsGroups(m, if (showConnection) onOpenSources else null, onOpenConnection) { edit = it } },
            right = { if (showConnection) ConnectionContent(m, onOpenSync) else SourcesContent(m) },
        ),
    ) {
        item(key = "groups") { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { SettingsGroups(m, onOpenSources, onOpenConnection) { edit = it } } }
    }
    edit?.let { which -> NumberDialog(m, which) { edit = null } }
}

@Composable
private fun SettingsGroups(m: AppModel, onOpenSources: (() -> Unit)?, onOpenConnection: () -> Unit, onEdit: (String) -> Unit) {
    val sdk = m.sdk
    val hc = m.catalog.healthConnect
    val s = m.sync
    SectionLabel("Подключение")
    HbListCard {
        HbRow(
            "Подключение",
            when {
                s.isServer && s.server != null -> s.server.host + if (s.cellularAllowed) " · в любой сети" else " · только Wi‑Fi"
                s.isServer -> "Не сопряжён"
                s.paired != null -> "${s.paired.name ?: s.paired.host} · домашний Wi‑Fi"
                else -> "Не сопряжён"
            },
            value = s.mode.titleRu,
            leading = { HbBadge(if (s.isServer) Sym.Cloud else Sym.Computer, Hb.colors.acc) },
            onClick = onOpenConnection, enabled = !s.busy, trailing = { Chevron() },
        )
    }
    SectionLabel("Источники данных")
    HbListCard {
        HbRow(
            "Samsung Health Data SDK",
            when {
                !sdk.included -> "Не включён в эту сборку"
                sdk.connection == null -> "Не подключено"
                sdk.connection.status == SdkConnectionStatus.CONNECTED ->
                    "Подключено · разрешения ${sdk.connection.granted.size} из ${sdk.connection.granted.size + sdk.connection.missing.size}"
                else -> sdk.connection.status.titleRu.replaceFirstChar { it.uppercase() }
            },
            leading = { HbBadge(Sym.MonitorHeart, DataStyles.steps.color) },
            onClick = onOpenSources, trailing = onOpenSources?.let { { Chevron() } },
        )
        RowDivider()
        HbRow(
            "Health Connect", hc?.let { it.status.titleRu.replaceFirstChar { c -> c.uppercase() } + " · данные других приложений" } ?: "Проверяю…",
            leading = { HbBadge(Sym.HealthAndSafety, DataStyles.water.color) },
            onClick = onOpenSources, trailing = onOpenSources?.let { { Chevron() } },
        )
        RowDivider()
        HbRow(
            "Каталог типов",
            m.catalog.types?.let { t -> "Есть данные: ${t.count { it.status == TypeStatus.HAS_DATA }} из ${t.size} ${plural(t.size, "типа", "типов", "типов")}" }
                ?: "Ещё не построен",
            leading = { HbBadge(Sym.Dataset, DataStyles.body.color) },
            onClick = onOpenSources, trailing = onOpenSources?.let { { Chevron() } },
        )
    }
    SectionLabel("Отправка")
    HbListCard {
        HbRow(
            "Глубина первой загрузки", "Сколько дней читать при первой синхронизации", value = "${m.sync.days} дн.",
            leading = { HbBadge(Sym.History, DataStyles.temperature.color) }, onClick = { onEdit(DAYS) }, enabled = !m.sync.busy,
            trailing = { Icon(Sym.Edit, null, tint = Hb.colors.mute) },
        )
        RowDivider()
        HbRow(
            "Попыток отправки пакета подряд", "Пауза 2, 4, 8… с; если ПК не ответил — проверка через 15, 30, 60 мин",
            value = m.sync.sendAttempts, leading = { HbBadge(Sym.Replay, DataStyles.activity.color) },
            onClick = { onEdit(ATTEMPTS) }, enabled = !m.sync.busy, trailing = { Icon(Sym.Edit, null, tint = Hb.colors.mute) },
        )
    }
    WatchSettings(m.watch, m.watchActions)
    NotificationSettings(m)
    SectionLabel("О приложении")
    HbListCard {
        m.catalog.device?.let { d ->
            HbRow("Устройство", "${d.manufacturer} ${d.model} · Android ${d.androidRelease}, API ${d.sdkInt}", leading = { HbBadge(Sym.Smartphone, Grey) })
            RowDivider()
        }
        HbRow(
            "HealthBridge ${m.catalog.appVersion}",
            if (sdk.included) "Сборка с Samsung Health Data SDK" else "Сборка без Samsung Health Data SDK",
            leading = { HbBadge(Sym.Info, Grey) },
        )
        RowDivider()
        HbRow(
            "Инструкция: сборка с SDK", "Откроется в браузере", leading = { HbBadge(Sym.MenuBook, Grey) },
            onClick = m.sdkActions.onOpenGuide, trailing = { Icon(Sym.OpenInNew, null, tint = Hb.colors.mute) },
        )
    }
    Note("В отчётах приложения нет значений здоровья: только модель устройства, версии, статусы типов, счётчики и даты.")
}

private const val DAYS = "days"
private const val ATTEMPTS = "attempts"

@Composable
private fun NumberDialog(m: AppModel, which: String, onDone: () -> Unit) {
    val days = which == DAYS
    AlertDialog(
        onDismissRequest = onDone,
        confirmButton = { TextButton(onClick = onDone) { Text("Готово") } },
        title = { Text(if (days) "Глубина первой загрузки" else "Попыток отправки пакета подряд") },
        text = {
            HbField(
                if (days) m.sync.days else m.sync.sendAttempts,
                if (days) m.syncActions.onDays else m.syncActions.onSendAttempts,
                if (days) "Дней" else "От 1 до 10",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                supporting = if (days) "Действует для первой загрузки и для «Загрузить заново»."
                else "Между попытками пауза 2, 4, 8… с. Если ПК не ответил — следующая проверка через 15, 30, 60 мин.",
            )
        },
        containerColor = Hb.colors.card,
    )
}

/** Подэкран «Подключение» на телефоне. */
@Composable
fun ConnectionScreen(m: AppModel, onBack: () -> Unit, onOpenSync: () -> Unit) {
    HbScreen(title = "Подключение", subtitle = "Куда телефон отправляет данные", wide = false, onBack = onBack) {
        item(key = "connection") { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { ConnectionContent(m, onOpenSync) } }
    }
}

/**
 * Выбор подключения (S10, docs/PROTOCOL.md «Выбор подключения на телефоне»): сервер или ПК дома — у каждого своё
 * сопряжение; активно одно. Смена подключения очищает очередь и сбрасывает отметки чтения (с предупреждением).
 */
@Composable
fun ConnectionContent(m: AppModel, onOpenSync: () -> Unit) {
    val c = Hb.colors
    val s = m.sync
    val a = m.syncActions
    ConnCard(
        title = "Сервер", icon = Sym.Cloud, active = s.isServer, busy = s.busy,
        what = "Из любой сети: Wi‑Fi или мобильный интернет. Claude читает данные через коннектор и на телефоне.",
        rows = s.server?.let { listOf("Адрес" to it.url, "Имя" to (it.name ?: "—"), "Сертификат" to "проверяет система") }.orEmpty(),
        paired = s.server != null, onSelect = { a.onMode(io.github.maximiliandelesion.healthbridge.sync.ConnMode.SERVER) }, onPair = onOpenSync,
    )
    ConnCard(
        title = "ПК дома", icon = Sym.Computer, active = !s.isServer, busy = s.busy,
        what = "Только в домашней сети Wi‑Fi, пока ПК включён. Запасной вариант.",
        rows = s.paired?.let { listOf("Адрес" to "${it.host}:${it.port}", "Имя" to (it.name ?: "—"), "Отпечаток" to PcClient.groupFingerprint(it.fp).take(19) + "…") }.orEmpty(),
        paired = s.paired != null, onSelect = { a.onMode(io.github.maximiliandelesion.healthbridge.sync.ConnMode.PC) }, onPair = onOpenSync,
    )
    SectionLabel("Сеть для сервера")
    HbListCard {
        HbRow(
            "Через мобильный интернет",
            if (s.cellularAllowed) "Отправлять в любой сети, в том числе через VPN и мобильный интернет"
            else "Фоновая отправка ждёт Wi‑Fi без тарификации; кнопка «Синхронизировать» работает всегда",
            leading = { HbBadge(Sym.SignalCellular, DataStyles.activity.color) },
            trailing = { HbSwitch(s.cellularAllowed, a.onCellular, enabled = !s.busy) },
        )
    }
    Note(
        "Смена подключения очищает очередь пакетов на телефоне и сбрасывает отметки чтения: новое место получит данные за " +
            "${s.days} дн. и сверку удалений, без дублей. Историю старше переносят копией базы ПК (healthbridge import-db). " +
            "Сопряжение второго подключения при смене не стирается.",
        color = c.sub,
    )
}

@Composable
private fun ConnCard(
    title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, active: Boolean, busy: Boolean, what: String,
    rows: List<Pair<String, String>>, paired: Boolean, onSelect: () -> Unit, onPair: () -> Unit,
) {
    val c = Hb.colors
    HbCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HbBadge(icon, if (active) c.acc else Grey)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = HbType.item, color = c.ink)
                Text(what, style = HbType.small, color = c.sub)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (active) StatusPill("активно", StepStatus.OK)
                    StatusPill(if (paired) "сопряжено" else "не сопряжено", if (paired) StepStatus.OK else StepStatus.WAITING)
                }
            }
        }
        if (rows.isNotEmpty()) KeyValueBox(rows)
        when {
            !active -> HbButton("Сделать активным", onSelect, Modifier.fillMaxWidth(), kind = BtnKind.TONAL, enabled = !busy, small = true)
            !paired -> HbButton("Сопрячь", onPair, Modifier.fillMaxWidth(), icon = Sym.QrCodeScanner, enabled = !busy, small = true)
        }
    }
}

/** Подэкран «Источники данных» на телефоне. */
@Composable
fun SourcesScreen(m: AppModel, onBack: () -> Unit) {
    HbScreen(title = "Источники данных", subtitle = "Откуда HealthBridge читает данные", wide = false, onBack = onBack) {
        item(key = "sources") { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { SourcesContent(m) } }
    }
}

/** Samsung Health Data SDK, Health Connect и каталог типов (бывшие карточки главного экрана). */
@Composable
fun SourcesContent(m: AppModel) {
    SdkCard(m)
    SdkScanCard(m)
    HcCard(m)
    CatalogCard(m)
}

@Composable
private fun SdkCard(m: AppModel) {
    val c = Hb.colors
    val s = m.sdk
    val a = m.sdkActions
    val sh = m.catalog.samsungHealth
    HbCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HbBadge(Sym.MonitorHeart, DataStyles.steps.color)
            // Метка статуса — под названием, чтобы длинное название не переносилось на узкой колонке Fold.
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Samsung Health Data SDK", style = HbType.item, color = c.ink)
                Text(if (s.included) "SDK ${s.sdkVersion ?: "?"} · только чтение" else "Не включён в эту сборку", style = HbType.small, color = c.sub)
                when (s.connection?.status) {
                    SdkConnectionStatus.CONNECTED -> StatusPill("Подключено", StepStatus.OK)
                    SdkConnectionStatus.ERROR -> StatusPill("Ошибка", StepStatus.ERROR)
                    else -> {}
                }
            }
        }
        val rows = buildList {
            if (sh != null) add(
                "Samsung Health" to if (sh.installed) "${sh.versionName} · " + when (sh.meetsDataSdkMinVersion) {
                    true -> "подходит"
                    false -> "нужна ≥ ${sh.dataSdkMinVersion}"
                    null -> "?"
                } else "не установлен",
            )
            s.connection?.takeIf { it.status == SdkConnectionStatus.CONNECTED }?.let { add("Разрешения на чтение" to "${it.granted.size} из ${it.granted.size + it.missing.size}") }
            s.scan?.let { sc -> add("Проба" to "есть данные: ${sc.types.count { it.status == SdkTypeStatus.HAS_DATA }} из ${sc.types.size}") }
        }
        if (rows.isNotEmpty()) KeyValueBox(rows)
        if (!s.included) {
            Text(
                "Без SDK доступно только то, что Samsung Health передаёт в Health Connect (без отрезков плавания, почти без сна и " +
                    "восстановления). Для полного набора данных соберите приложение сами: библиотеку SDK Samsung распространять не " +
                    "разрешает, поэтому её нет в готовых сборках.",
                style = HbType.small, color = c.sub,
            )
            HbButton("Инструкция: сборка с SDK", a.onOpenGuide, icon = Sym.OpenInNew, kind = BtnKind.OUTLINE, small = true)
            return@HbCard
        }
        if (s.connection?.status != SdkConnectionStatus.CONNECTED) {
            Text("Нужен режим разработчика Samsung Health: ${SdkHints.DEVELOPER_MODE_STEPS}", style = HbType.small, color = c.sub)
        }
        s.connection?.let { conn ->
            if (conn.status != SdkConnectionStatus.CONNECTED) {
                Text("Подключение: ${conn.status.titleRu}" + (conn.error?.let { " — $it" } ?: ""), style = HbType.body, color = c.err)
                conn.errorMessage?.let { Text(it, style = HbType.small, color = c.sub) }
            }
        }
        (SdkHints.forConnection(s.connection) ?: SdkHints.forScan(s.scan))?.let { Text(it, style = HbType.small, color = c.warn) }
        s.progress?.let { p ->
            HbProgress(if (p.total > 0) p.done.toFloat() / p.total else 0f)
            Text(if (p.currentTitle != null) "Тип ${p.done + 1} из ${p.total}: ${p.currentTitle}" else "Подготовка…", style = HbType.small, color = c.sub)
        }
        s.error?.let { Text(it, style = HbType.small, color = c.err) }
        ButtonFlow {
            HbButton("Подключить", a.onConnect, kind = BtnKind.TONAL, enabled = !s.busy, small = true)
            HbButton("Разрешения SDK", a.onRequestPermissions, kind = BtnKind.TONAL, enabled = !s.busy, small = true)
            if (s.connection?.resolvable == true) HbButton("Исправить", a.onResolve, kind = BtnKind.TONAL, enabled = !s.busy, small = true)
            HbButton(if (s.scan == null) "Запустить пробу" else "Повторить пробу", a.onScan, enabled = !s.busy, small = true)
            HbButton("Отчёт SDK", a.onCopyReport, icon = Sym.ContentCopy, kind = BtnKind.OUTLINE, enabled = !s.busy, small = true)
            HbButton("Инструкция", a.onOpenGuide, icon = Sym.OpenInNew, kind = BtnKind.OUTLINE, small = true)
        }
        Text("В отчёте SDK нет значений здоровья: только типы, счётчики, даты и названия полей.", style = HbType.small, color = c.sub)
    }
}

@Composable
private fun SdkScanCard(m: AppModel) {
    val scan = m.sdk.scan ?: return
    val c = Hb.colors
    var open by rememberSaveable { mutableStateOf(false) }
    HbListCard {
        HbRow(
            "Результаты пробы SDK", "Есть данные: ${scan.types.count { it.status == SdkTypeStatus.HAS_DATA }} из ${scan.types.size} типов",
            leading = { HbBadge(Sym.Science, DataStyles.spo2.color) }, onClick = { open = !open },
            trailing = { Icon(if (open) Sym.ExpandLess else Sym.ExpandMore, null, tint = c.mute) },
        )
        if (open) {
            Column(Modifier.padding(bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                scan.types.forEach { Text(SdkReportFormatter.typeLine(it), style = HbType.small, color = c.ink) }
                if (scan.sports.isNotEmpty()) {
                    Text("Тренировки по видам спорта", style = HbType.label, color = c.sub, modifier = Modifier.padding(top = 8.dp))
                    scan.sports.forEach { Text(SdkReportFormatter.sportLine(it), style = HbType.small, color = c.ink) }
                }
            }
        }
    }
}

@Composable
private fun HcCard(m: AppModel) {
    val c = Hb.colors
    val hc = m.catalog.healthConnect ?: return
    val a = m.catalogActions
    HbCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HbBadge(Sym.HealthAndSafety, DataStyles.water.color)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Health Connect", style = HbType.item, color = c.ink)
                Text("Только данные других приложений", style = HbType.small, color = c.sub)
                StatusPill(hc.status.titleRu.replaceFirstChar { it.uppercase() }, if (hc.status == HcStatus.AVAILABLE) StepStatus.OK else StepStatus.WARN)
            }
        }
        val rows = buildList {
            hc.packages.forEach { (pkg, ver) -> add(pkg to ver) }
            if (hc.status == HcStatus.AVAILABLE) {
                add("Чтение в фоне" to grant(hc.backgroundReadGranted))
                add("История старше 30 дней" to grant(hc.historyReadGranted))
            }
        }
        if (rows.isNotEmpty()) KeyValueBox(rows)
        when (hc.status) {
            HcStatus.NOT_INSTALLED -> HbButton("Установить Health Connect", a.onInstallHealthConnect, small = true)
            HcStatus.UPDATE_REQUIRED -> HbButton("Обновить Health Connect", a.onInstallHealthConnect, small = true)
            HcStatus.AVAILABLE -> ButtonFlow {
                HbButton("Выдать разрешения", a.onRequestPermissions, kind = BtnKind.TONAL, enabled = m.catalog.permissionsToRequest.isNotEmpty(), small = true)
                HbButton("Настройки", a.onOpenHealthConnectSettings, kind = BtnKind.OUTLINE, small = true)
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
private fun CatalogCard(m: AppModel) {
    val c = Hb.colors
    val st = m.catalog
    val a = m.catalogActions
    val types = st.types
    SectionLabel("Каталог Health Connect" + (types?.let { t -> " · есть данные: ${t.count { it.status == TypeStatus.HAS_DATA }} из ${t.size}" } ?: ""))
    if (st.progress != null || st.error != null || types == null) {
        HbCard(spacing = 10.dp) {
            st.progress?.let { p ->
                Text(if (p.currentTitle != null) "Тип ${p.done + 1} из ${p.total}: ${p.currentTitle}" else "Подготовка…", style = HbType.body, color = c.ink)
                HbProgress(if (p.total > 0) p.done.toFloat() / p.total else 0f)
            }
            if (types == null && st.progress == null) Text("Каталог ещё не построен: какие типы Health Connect есть на телефоне и сколько в них записей.", style = HbType.body, color = c.sub)
            st.error?.let { Text(it, style = HbType.small, color = c.err) }
        }
    }
    if (types != null) {
        for (cat in Category.entries) {
            val inCat = types.filter { it.category == cat }
            if (inCat.isEmpty()) continue
            val style = DataStyles.forCategory(cat)
            HbListCard {
                Text(cat.titleRu, style = HbType.label, color = c.sub, modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
                inCat.forEachIndexed { i, t ->
                    if (i > 0) RowDivider()
                    val line = when (t.status) {
                        TypeStatus.HAS_DATA -> buildString {
                            append("${t.records}${if (t.truncated) "+" else ""} зап.")
                            if (t.firstDate != null) append(" · ${t.firstDate} … ${t.lastDate}")
                            if (t.origins.isNotEmpty()) append(" · " + t.origins.keys.joinToString())
                        }
                        TypeStatus.ERROR -> "ошибка чтения: ${t.error}"
                        else -> t.status.titleRu
                    }
                    val (icon, tint) = when (t.status) {
                        TypeStatus.HAS_DATA -> Sym.CheckCircle to c.ok
                        TypeStatus.NO_PERMISSION -> Sym.Block to c.err
                        TypeStatus.ERROR -> Sym.Error to c.err
                        else -> Sym.RadioButtonUnchecked to c.mute
                    }
                    HbRow(
                        t.title + if (t.expected) "*" else "", line,
                        leading = { HbBadge(DataStyles.forHcId(t.id).takeIf { it != DataStyles.other }?.icon ?: style.icon, style.color, size = 34.dp) },
                        trailing = { Icon(icon, contentDescription = t.status.titleRu, tint = tint) },
                    )
                }
            }
        }
        Note("* — тип из ожидаемого списка ТЗ. Даты — UTC.")
    }
    ButtonFlow {
        HbButton(
            if (types == null) "Построить каталог" else "Обновить", a.onScan, icon = Sym.Refresh, kind = BtnKind.TONAL, small = true,
            enabled = !st.scanning && st.healthConnect?.status == HcStatus.AVAILABLE,
        )
        HbButton("Отчёт каталога", a.onCopyReport, icon = Sym.ContentCopy, kind = BtnKind.OUTLINE, small = true, enabled = !st.scanning && st.device != null)
    }
    Note("В отчёте нет значений здоровья: только модель устройства, версии, статусы типов, число записей и даты.")
}

/**
 * 1.3.2: постоянное уведомление «HealthBridge: связь с сервером / ПК». Это уведомление службы переднего плана: без
 * него Android службу не держит, а без службы One UI убивает слушатель сети закрытого приложения. Поэтому выключить
 * уведомление = выключить службу («Надёжно в фоне»); отправка остаётся по расписанию WorkManager и событию «сеть
 * появилась», но система может откладывать их. Предупреждение о заряде часов от службы не зависит.
 */
@Composable
private fun NotificationSettings(m: AppModel) {
    val s = m.sync
    val where = if (s.isServer) "сервером" else "ПК"
    SectionLabel("Уведомления")
    HbListCard {
        HbRow(
            "Постоянное уведомление о подключении",
            when {
                !s.autoEnabled -> "Автоматическая отправка выключена — уведомления нет"
                s.reliableEnabled -> "«HealthBridge: связь с $where» и время отправки. Пока оно есть, служба отправляет данные сразу, как появится сеть"
                else -> "Выключено: службы и уведомления нет. Данные уходят по расписанию раз в 15 минут и при появлении сети, " +
                    "но One UI может откладывать это, пока телефоном не пользуются, — на час и дольше"
            },
            leading = { HbBadge(Sym.Notifications, Hb.colors.acc) },
            trailing = { HbSwitch(s.reliableEnabled, m.syncActions.onReliable, enabled = s.autoEnabled) },
        )
        RowDivider()
        HbRow(
            "Предупреждение о заряде часов",
            "Отдельное уведомление, приходит и без постоянного уведомления — настройки в разделе «Часы»",
            leading = { HbBadge(Sym.Watch, Hb.colors.ok) },
        )
    }
}
