package io.github.maximiliandelesion.healthbridge.work

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Журнал событий (ТЗ D-2): время, уровень, шаг цепочки (1–10, если событие относится к шагу), кто, что произошло.
 * Только события, коды и счётчики — без значений здоровья (S-7). Хранится в файле приложения, последние [MAX] строк.
 * Строка: `дд.ММ ЧЧ:мм:сс · W8 · служба · текст` (уровень I/W/E и номер шага); строки версий до 0.5.0 — без уровня.
 */
class BgLog(private val file: File) {
    enum class Level(val mark: Char) { I('I'), W('W'), E('E') }

    data class Line(val raw: String, val time: String, val level: Level, val step: Int?, val source: String, val text: String)

    fun add(source: String, text: String, level: Level = Level.I, step: Int? = null, now: Instant = Instant.now()) = synchronized(LOCK) {
        val tag = level.mark + (step?.toString() ?: "")
        val line = "${FMT.format(now.atZone(ZoneId.systemDefault()))} · $tag · $source · ${text.replace('\n', ' ')}"
        val lines = (read() + line).takeLast(MAX)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(lines.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(file)) {
            file.writeText(lines.joinToString("\n", postfix = "\n"))
            tmp.delete()
        }
    }

    /** Строки от старых к новым. */
    fun read(): List<String> = synchronized(LOCK) {
        if (!file.exists()) emptyList() else file.readLines().filter { it.isNotBlank() }
    }

    fun lines(): List<Line> = read().map(::parse)

    fun clear() = synchronized(LOCK) { file.delete(); Unit }

    companion object {
        const val MAX = 400
        private val LOCK = Any()
        private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")
        private val TAG_RE = Regex("^[IWE]([1-9]|10)?$")

        fun of(context: Context) = BgLog(File(context.applicationContext.filesDir, "bglog.txt"))

        fun parse(raw: String): Line {
            val parts = raw.split(" · ", limit = 4)
            if (parts.size == 4 && TAG_RE.matches(parts[1])) {
                val level = Level.entries.first { it.mark == parts[1][0] }
                return Line(raw, parts[0], level, parts[1].drop(1).toIntOrNull(), parts[2], parts[3])
            }
            val old = raw.split(" · ", limit = 3)
            return if (old.size == 3) Line(raw, old[0], guessLevel(old[2]), null, old[1], old[2])
            else Line(raw, "", Level.I, null, "", raw)
        }

        /** Строки прежних версий без уровня: ошибки узнаём по словам. */
        private fun guessLevel(text: String): Level = when {
            text.contains("ошибка") || text.contains("не запустилась") -> Level.E
            text.contains("не отвечает") || text.contains("не найден") || text.contains("остановлена системой") -> Level.W
            else -> Level.I
        }

        /** Какая сеть у приложения сейчас: для записи в журнал (Wi-Fi, мобильная, VPN, тарификация). */
        fun network(context: Context): String {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return "сеть: ?"
            val n = cm.activeNetwork ?: return "сеть: нет"
            val c = cm.getNetworkCapabilities(n) ?: return "сеть: нет сведений"
            val parts = buildList {
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("мобильная")
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("Ethernet")
                add(if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "без тарификации" else "с тарификацией")
            }
            return "сеть: " + parts.joinToString(", ")
        }
    }
}
