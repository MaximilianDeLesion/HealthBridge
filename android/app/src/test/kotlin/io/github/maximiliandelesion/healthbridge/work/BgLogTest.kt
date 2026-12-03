package io.github.maximiliandelesion.healthbridge.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class BgLogTest {
    @Test
    fun keepsLastLinesInOrder() {
        val dir = Files.createTempDirectory("bglog").toFile()
        val log = BgLog(dir.resolve("bglog.txt"))
        val t = Instant.parse("2026-12-03T10:00:00Z")
        repeat(BgLog.MAX + 5) { log.add("по расписанию", "попытка $it", now = t.plusSeconds(it.toLong())) }
        val lines = BgLog(dir.resolve("bglog.txt")).read()
        assertEquals(BgLog.MAX, lines.size)
        assertTrue(lines.first().endsWith("по расписанию · попытка 5"))
        assertTrue(lines.last().endsWith("попытка ${BgLog.MAX + 4}"))
        log.add("служба", "две\nстроки")
        assertTrue(log.read().last().endsWith("служба · две строки"))
        log.clear()
        assertEquals(0, log.read().size)
        dir.deleteRecursively()
    }
}
