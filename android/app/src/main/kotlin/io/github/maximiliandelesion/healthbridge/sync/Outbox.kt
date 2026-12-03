package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.serialization.encodeToString
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Очередь неотправленных пакетов на телефоне (ТЗ A-17, docs/PROTOCOL.md «Очередь и повторы»).
 * Пакет — файл `<номер>-<ключ типа>.json.gz` в [dir] (noBackupFilesDir: в резервную копию не попадает).
 * Пакет собирается один раз и отправляется с тем же batch_id, пока ПК не ответит 200; порядок — по номеру.
 * Запись атомарная (временный файл + переименование): после сбоя или перезапуска очередь цела.
 */
class Outbox(private val dir: File) {
    data class Entry(val file: File, val seq: Long, val key: String)

    private val lock = Any()
    private var nextSeq = -1L

    private fun scan(): List<Entry> = (dir.listFiles() ?: emptyArray())
        .filter { it.isFile && it.name.endsWith(SUFFIX) }
        .mapNotNull { f ->
            val seq = f.name.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
            Entry(f, seq, f.name.substringAfter('-').removeSuffix(SUFFIX))
        }
        .sortedBy { it.seq }

    fun entries(): List<Entry> = synchronized(lock) { scan() }

    val size: Int get() = entries().size

    val bytes: Long get() = entries().sumOf { it.file.length() }

    /**
     * Кладёт пакеты типа [key] в конец очереди. Бросает IOException, если записать не удалось.
     * Возвращает размеры пакетов (байт JSON, байт после gzip) — для шага «Сборка пакета» экрана отладки.
     */
    fun enqueue(key: String, batches: List<OutBatch>): List<Pair<Long, Long>> = synchronized(lock) {
        if (batches.isEmpty()) return@synchronized emptyList()
        dir.mkdirs()
        if (nextSeq < 0) nextSeq = (scan().lastOrNull()?.seq ?: 0L) + 1
        val safeKey = key.replace(Regex("[^A-Za-z0-9._]"), "_")
        val sizes = ArrayList<Pair<Long, Long>>()
        for (b in batches) {
            val name = "%012d-%s%s".format(nextSeq++, safeKey, SUFFIX)
            val tmp = File(dir, "$name.tmp")
            val json = ProtocolJson.encodeToString(b).toByteArray()
            GZIPOutputStream(tmp.outputStream()).use { it.write(json) }
            val gz = tmp.length()
            if (!tmp.renameTo(File(dir, name))) {
                tmp.delete()
                throw java.io.IOException("cannot write outbox file")
            }
            sizes += json.size.toLong() to gz
        }
        sizes
    }

    fun read(e: Entry): OutBatch =
        ProtocolJson.decodeFromString(GZIPInputStream(e.file.inputStream()).use { it.readBytes() }.toString(Charsets.UTF_8))

    fun remove(e: Entry) = synchronized(lock) { e.file.delete(); Unit }

    fun clear() = synchronized(lock) { scan().forEach { it.file.delete() } }

    companion object {
        private const val SUFFIX = ".json.gz"
        /** Больше — новые данные не читаются, пока очередь не уйдёт (данные и так лежат в источнике). */
        const val MAX_BYTES = 200L * 1024 * 1024
        /** С этого размера экран предупреждает, что очередь почти заполнена (80 %). */
        const val WARN_BYTES = MAX_BYTES / 5 * 4
    }
}
