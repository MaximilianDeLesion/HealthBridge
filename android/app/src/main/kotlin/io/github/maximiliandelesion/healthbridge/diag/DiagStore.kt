package io.github.maximiliandelesion.healthbridge.diag

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Последние трассы прогонов для экрана отладки: отдельно синхронизация, пробный прогон и «Проверить ПК»
 * (файлы приложения, без значений здоровья). Содержимое пакета пробного прогона (D-4) — только в памяти.
 */
class DiagStore(private val dir: File) {
    private fun file(kind: String) = File(dir, "trace-$kind.json")

    fun save(t: SyncTrace) = synchronized(LOCK) {
        dir.mkdirs()
        val text = JSON.encodeToString(t)
        val tmp = File(dir, "trace-${t.kind}.json.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file(t.kind))) {
            file(t.kind).writeText(text)
            tmp.delete()
        }
    }

    fun load(kind: String): SyncTrace? = synchronized(LOCK) {
        runCatching { JSON.decodeFromString<SyncTrace>(file(kind).readText()) }.getOrNull()
    }

    fun clear() = synchronized(LOCK) { KINDS.forEach { file(it).delete() } }

    companion object {
        val KINDS = listOf("sync", "dry_run", "check")
        private val LOCK = Any()
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun of(context: Context) = DiagStore(File(context.applicationContext.filesDir, "diag"))

        /** Содержимое пакета последнего пробного прогона (первые записи): показывается по явному действию (D-4). */
        @Volatile
        var lastPreview: List<String> = emptyList()
    }
}
