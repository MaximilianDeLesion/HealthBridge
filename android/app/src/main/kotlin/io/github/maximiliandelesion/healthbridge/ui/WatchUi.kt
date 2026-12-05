package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.ui.theme.BtnKind
import io.github.maximiliandelesion.healthbridge.ui.theme.Hb
import io.github.maximiliandelesion.healthbridge.ui.theme.HbBadge
import io.github.maximiliandelesion.healthbridge.ui.theme.HbButton
import io.github.maximiliandelesion.healthbridge.ui.theme.HbCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbField
import io.github.maximiliandelesion.healthbridge.ui.theme.HbListCard
import io.github.maximiliandelesion.healthbridge.ui.theme.HbProgress
import io.github.maximiliandelesion.healthbridge.ui.theme.HbRow
import io.github.maximiliandelesion.healthbridge.ui.theme.HbSwitch
import io.github.maximiliandelesion.healthbridge.ui.theme.HbType
import io.github.maximiliandelesion.healthbridge.ui.theme.RowDivider
import io.github.maximiliandelesion.healthbridge.ui.theme.SectionLabel
import io.github.maximiliandelesion.healthbridge.ui.theme.Sym
import io.github.maximiliandelesion.healthbridge.watch.WatchAlert
import io.github.maximiliandelesion.healthbridge.watch.WatchAlertSettings
import io.github.maximiliandelesion.healthbridge.watch.WatchBattery
import io.github.maximiliandelesion.healthbridge.watch.WatchReading
import io.github.maximiliandelesion.healthbridge.watch.WatchStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** S8: заряд часов на экранах телефона. */
data class WatchUiState(
    val last: WatchReading? = null,
    val settings: WatchAlertSettings = WatchAlertSettings(),
    /** Предупреждение сейчас показано (заряд ниже порога, часы не на зарядке). */
    val alertActive: Boolean = false,
    val nowMs: Long = System.currentTimeMillis(),
)

class WatchActions(
    val onAlert: (Boolean) -> Unit = {},
    val onThreshold: (Int) -> Unit = {},
    val onRepeat: (Boolean) -> Unit = {},
    val onOpenGuide: () -> Unit = {},
    /** 1.3.1: закрепить уведомление о заряде. */
    val onPinned: (Boolean) -> Unit = {},
)

class WatchViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<WatchUiState> = _state

    init {
        viewModelScope.launch { WatchBattery.updates.collect { _state.value = load() } }
    }

    private fun load(): WatchUiState {
        val s = WatchStore(getApplication<Application>())
        return WatchUiState(s.last, s.settings, s.alertedAt != null)
    }

    /** При открытии приложения: забрать заряд из Data Layer (если слушатель его пропустил), порог — на часы. */
    fun refresh() {
        _state.value = load()
        viewModelScope.launch(Dispatchers.IO) {
            // Заряд из Data Layer проверяется в onReading; нет его — проверить предупреждение по сохранённому (1.3.2).
            if (!WatchBattery.pull(getApplication<Application>())) WatchBattery.recheck(getApplication<Application>(), "открытие приложения")
            WatchBattery.pushConfig(getApplication<Application>())
            _state.value = load()
        }
    }

    fun set(s: WatchAlertSettings) {
        viewModelScope.launch(Dispatchers.IO) { WatchBattery.setSettings(getApplication<Application>(), s) }
    }

    companion object {
        const val GUIDE_URL = "https://github.com/MaximilianDeLesion/HealthBridge/blob/main/docs/WATCH.md"
    }
}

/** Часы давно молчат: дольше этого заряд не приходил (часы шлют хотя бы раз в 2 часа). */
private const val STALE_MS = 6L * 60 * 60 * 1000

/** Карточка «Часы» в «Сводке»: заряд, когда пришёл, порог. */
@Composable
fun WatchCard(w: WatchUiState, a: WatchActions) {
    val c = Hb.colors
    val r = w.last
    if (r == null) {
        HbCard(spacing = 12.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                HbBadge(Sym.Watch, c.mute, size = 48.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Заряд часов", style = HbType.title.copy(fontSize = 19.sp), color = c.ink)
                    Text("Часы ещё не присылали заряд", style = HbType.small, color = c.sub)
                }
            }
            Text(
                "Поставьте HealthBridge на Galaxy Watch и откройте его один раз — телефон предупредит, когда заряд часов " +
                    "будет ниже ${w.settings.threshold} %.",
                style = HbType.small, color = c.ink,
            )
            HbButton("Как поставить на часы", a.onOpenGuide, Modifier.fillMaxWidth(), kind = BtnKind.TONAL, icon = Sym.MenuBook)
        }
        return
    }
    val low = !r.charging && r.level < w.settings.threshold
    val color = when {
        r.charging -> c.ok
        low -> c.err
        r.level < w.settings.threshold + 15 -> c.warn
        else -> c.ok
    }
    val stale = w.nowMs - r.receivedAtMs > STALE_MS
    HbCard(spacing = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HbBadge(Sym.Watch, color, size = 48.dp, tint = c.card)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Заряд часов", style = HbType.title.copy(fontSize = 19.sp), color = c.ink)
                Text(
                    (if (r.charging) "На зарядке · " else "") + "обновлено ${ChainBuilder.fmtMs(r.atMs)}",
                    style = HbType.small, color = c.sub,
                )
            }
            Text("${r.level} %", style = HbType.num, color = if (low) c.err else c.ink)
        }
        HbProgress(r.level / 100f)
        val note = when {
            stale -> "Часы давно не присылали заряд: проверьте, что они рядом с телефоном и HealthBridge на них стоит."
            !w.settings.enabled -> "Предупреждение выключено (Настройки → Часы)."
            low -> "Ниже порога ${w.settings.threshold} % — уведомление показано. Поставьте часы на зарядку."
            else -> "Предупрежу, если заряд будет ниже ${w.settings.threshold} %."
        }
        Text(note, style = HbType.small, color = if (stale) c.warn else c.sub)
    }
}

/** Раздел «Часы» в «Настройках». */
@Composable
fun WatchSettings(w: WatchUiState, a: WatchActions) {
    var edit by rememberSaveable { mutableStateOf(false) }
    val s = w.settings
    SectionLabel("Часы")
    HbListCard {
        HbRow(
            "Предупреждать о заряде часов", "Уведомление, если заряд Galaxy Watch ниже порога",
            leading = { HbBadge(Sym.Watch, Hb.colors.ok) },
            trailing = { HbSwitch(s.enabled, a.onAlert) },
        )
        if (s.enabled) {
            RowDivider()
            HbRow(
                "Порог", "Предупреждать, если заряд ниже", value = "${s.threshold} %",
                leading = { HbBadge(Sym.Notifications, Hb.colors.warn) }, onClick = { edit = true },
                trailing = { Icon(Sym.Edit, null, tint = Hb.colors.mute) },
            )
            RowDivider()
            HbRow(
                "Повторять при падении", "Ещё раз на каждые ${WatchAlert.REPEAT_STEP} % ниже; иначе одно уведомление до зарядки",
                leading = { HbBadge(Sym.Replay, Hb.colors.acc) },
                trailing = { HbSwitch(s.repeat, a.onRepeat) },
            )
            RowDivider()
            HbRow(
                "Закрепить уведомление", "Смахнёте — появится снова, пока заряд ниже порога. Снимается, когда часы на зарядке",
                leading = { HbBadge(Sym.PushPin, Hb.colors.err) },
                trailing = { HbSwitch(s.pinned, a.onPinned) },
            )
        }
        RowDivider()
        HbRow(
            "Инструкция: HealthBridge на часах", w.last?.let { "Последний заряд пришёл ${ChainBuilder.fmtMs(it.receivedAtMs)}" } ?: "Часы ещё не присылали заряд",
            leading = { HbBadge(Sym.MenuBook, Hb.colors.mute) }, onClick = a.onOpenGuide,
            trailing = { Icon(Sym.OpenInNew, null, tint = Hb.colors.mute) },
        )
    }
    if (edit) ThresholdDialog(s.threshold, onDone = { v -> v?.let(a.onThreshold); edit = false })
}

@Composable
private fun ThresholdDialog(current: Int, onDone: (Int?) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current.toString()) }
    val parsed = WatchAlert.parseThreshold(text)
    AlertDialog(
        onDismissRequest = { onDone(null) },
        confirmButton = { TextButton(onClick = { onDone(parsed) }, enabled = parsed != null) { Text("Готово") } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Отмена") } },
        title = { Text("Порог заряда часов") },
        text = {
            Column(Modifier.padding(top = 4.dp)) {
                HbField(
                    text, { text = it }, "Процентов, от ${WatchAlertSettings.MIN_THRESHOLD} до ${WatchAlertSettings.MAX_THRESHOLD}",
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supporting = "Уведомление придёт, когда заряд часов станет ниже этого числа. Для проверки можно " +
                        "временно поставить порог на 1 % выше текущего заряда.",
                )
            }
        },
        containerColor = Hb.colors.card,
    )
}
