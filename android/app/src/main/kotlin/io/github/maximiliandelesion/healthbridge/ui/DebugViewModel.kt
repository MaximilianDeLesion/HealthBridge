package io.github.maximiliandelesion.healthbridge.ui

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.maximiliandelesion.healthbridge.BuildConfig
import io.github.maximiliandelesion.healthbridge.diag.Banner
import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.ChainStep
import io.github.maximiliandelesion.healthbridge.diag.DebugReport
import io.github.maximiliandelesion.healthbridge.diag.DiagStore
import io.github.maximiliandelesion.healthbridge.diag.EnvProbe
import io.github.maximiliandelesion.healthbridge.diag.EnvSnapshot
import io.github.maximiliandelesion.healthbridge.diag.SyncTrace
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import io.github.maximiliandelesion.healthbridge.work.BgLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DebugUiState(
    val steps: List<ChainStep> = emptyList(),
    val banner: Banner? = null,
    /** Идёт «Проверить ПК». */
    val checking: Boolean = false,
    /** Журнал, новые сверху, с фильтром. */
    val log: List<BgLog.Line> = emptyList(),
    val logTotal: Int = 0,
    val logStep: Int? = null,
    val logProblemsOnly: Boolean = false,
    val expanded: Set<Int> = emptySet(),
    /** D-4: содержимое пакета пробного прогона — только по явному действию. */
    val previewShown: Boolean = false,
    val preview: List<String> = emptyList(),
    /** Последняя синхронизация (не пробный прогон): что прочитано по типам — только счётчики. */
    val lastSync: LastSync? = null,
)

/** Итог чтения последней синхронизации для «Сводки» (S9): из трассы, без значений здоровья. */
/** [toServer] — синхронизация шла на сервер (иначе на ПК дома): от этого зависят подписи «на сервер / на ПК». */
data class LastSync(val atMs: Long, val types: List<TypeCount>, val toServer: Boolean = false)

data class TypeCount(val key: String, val title: String, val records: Int, val points: Int, val error: String? = null)

fun lastSyncOf(traces: List<SyncTrace>): LastSync? =
    traces.filter { it.kind == "sync" && it.read != null }.maxByOrNull { it.atMs }?.let { t ->
        LastSync(t.finishedMs ?: t.atMs, t.read!!.types.map { TypeCount(it.key, it.title, it.records, it.points, it.error) },
            toServer = t.mode == ConnMode.SERVER.key)
    }

/** Экран отладки (ТЗ, раздел 7): 10 шагов, плашка D-1, журнал D-2, «Проверить ПК» и отчёт D-3. */
class DebugViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(DebugUiState())
    val state: StateFlow<DebugUiState> = _state.asStateFlow()
    @Volatile private var env: EnvSnapshot? = null
    @Volatile private var traces: List<SyncTrace> = emptyList()

    init {
        refresh()
    }

    /** Пересобрать цепочку: состояние телефона (с SDK и Health Connect), последняя трасса, журнал. */
    fun refresh() {
        viewModelScope.launch {
            val (e, t) = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                EnvProbe.full(app) to DiagStore.KINDS.mapNotNull { DiagStore.of(app).load(it) }
            }
            env = e
            traces = t
            val latest = t.maxByOrNull { it.atMs }
            val steps = ChainBuilder.build(e, latest)
            _state.update {
                it.copy(steps = steps, banner = ChainBuilder.banner(steps, e, latest), preview = DiagStore.lastPreview, lastSync = lastSyncOf(t))
            }
            refreshLog()
        }
    }

    fun refreshLog() {
        val all = BgLog.of(getApplication()).lines().asReversed()
        _state.update { s ->
            val filtered = all.filter { l ->
                (s.logStep == null || l.step == s.logStep) && (!s.logProblemsOnly || l.level != BgLog.Level.I)
            }
            s.copy(log = filtered.take(LOG_SHOWN), logTotal = filtered.size)
        }
    }

    fun setLogStep(step: Int?) {
        _state.update { it.copy(logStep = step) }
        refreshLog()
    }

    fun setProblemsOnly(v: Boolean) {
        _state.update { it.copy(logProblemsOnly = v) }
        refreshLog()
    }

    fun toggle(n: Int) = _state.update { it.copy(expanded = if (n in it.expanded) it.expanded - n else it.expanded + n) }

    fun togglePreview() = _state.update { it.copy(previewShown = !it.previewShown, preview = DiagStore.lastPreview) }

    fun clearLog() {
        BgLog.of(getApplication()).clear()
        refreshLog()
    }

    /** «Проверить ПК»: поиск, hello, статус — без чтения и отправки данных. */
    fun check() {
        if (_state.value.checking) return
        viewModelScope.launch {
            _state.update { it.copy(checking = true) }
            try {
                withContext(Dispatchers.IO) { SyncRunner.check(getApplication()) }
            } finally {
                _state.update { it.copy(checking = false) }
                refresh()
            }
        }
    }

    /** Журнал с текущим фильтром, от старых к новым — для копирования и сохранения в файл. */
    fun logText(): String {
        val s = _state.value
        return BgLog.of(getApplication()).lines()
            .filter { l -> (s.logStep == null || l.step == s.logStep) && (!s.logProblemsOnly || l.level != BgLog.Level.I) }
            .joinToString("\n") { it.raw }
    }

    /** Отчёт отладки (D-3): без значений здоровья и без содержимого пакета. */
    fun reportText(): String {
        val app = getApplication<Application>()
        val e = env ?: EnvProbe.light(app)
        val st = _state.value
        val store = SyncStore(app)
        val ver = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"
        return DebugReport.text(
            app = "$ver (" + (if (BuildConfig.SAMSUNG_SDK) "с Samsung Health Data SDK" else "без SDK") + ")",
            device = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            env = e, steps = st.steps, banner = st.banner ?: ChainBuilder.banner(st.steps, e, null), traces = traces,
            log = BgLog.of(app).read().takeLast(REPORT_LOG_LINES), tokenEncrypted = store.tokenEncrypted,
            sendAttempts = store.sendAttempts,
        )
    }

    companion object {
        const val LOG_SHOWN = 40
        const val REPORT_LOG_LINES = 150
    }
}
