package io.github.maximiliandelesion.healthbridge.work

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Журнал фоновых попыток, который видно на экране (блок «Автоматически»): время, кто запустил, итог.
 * Только события и счётчики — без значений здоровья. Хранится в файле приложения, последние [MAX] строк.
 */
class BgLog(private val file: File) {
    fun add(source: String, text: String, now: Instant = Instant.now()) = synchronized(LOCK) {
        val line = "${FMT.format(now.atZone(ZoneId.systemDefault()))} · $source · ${text.replace('\n', ' ')}"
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

    fun clear() = synchronized(LOCK) { file.delete(); Unit }

    companion object {
        const val MAX = 60
        private val LOCK = Any()
        private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")

        fun of(context: Context) = BgLog(File(context.applicationContext.filesDir, "bglog.txt"))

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
