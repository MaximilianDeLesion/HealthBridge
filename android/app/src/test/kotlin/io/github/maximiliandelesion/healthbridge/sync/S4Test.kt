package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class S4Test {
    private val fp = "ab".repeat(32)
    private val link = PcLink("192.168.1.20", 8765, fp, "PC", "token")

    private fun batch(id: String, records: Int = 1) = OutBatch(
        id, "dev", "2026-12-03T10:00:00+03:00",
        records = List(records) { OutRecord("samsung_sdk", "exercise_session", "$id-$it", "2026-12-03T09:00:00+03:00") },
    )

    // --- очередь (A-17) ---------------------------------------------------------------------------------------
    @Test
    fun outboxKeepsOrderAndSurvivesReopen() {
        val dir = Files.createTempDirectory("outbox").toFile()
        val q = Outbox(dir)
        q.enqueue("sdk.EXERCISE", listOf(batch("a"), batch("b")))
        q.enqueue("sdk.BLOOD_OXYGEN", listOf(batch("c")))
        // «Перезапуск приложения»: новый объект над той же папкой.
        val q2 = Outbox(dir)
        val e = q2.entries()
        assertEquals(listOf("a", "b", "c"), e.map { q2.read(it).batchId })
        assertEquals(listOf("sdk.EXERCISE", "sdk.EXERCISE", "sdk.BLOOD_OXYGEN"), e.map { it.key })
        q2.remove(e[0])
        q2.enqueue("hc.Steps", listOf(batch("d")))
        assertEquals(listOf("b", "c", "d"), q2.entries().map { q2.read(it).batchId })
        assertEquals("b", q.read(q.entries().first()).batchId) // старый объект видит те же файлы
        assertTrue(q2.bytes > 0)
        q2.clear()
        assertEquals(0, Outbox(dir).size)
        dir.deleteRecursively()
    }

    @Test
    fun outboxRoundTripKeepsBatch() {
        val dir = Files.createTempDirectory("outbox").toFile()
        val q = Outbox(dir)
        val b = batch("x", 3).copy(deleted = listOf(DeletedItem("samsung_sdk", "exercise_session", "u1")))
        q.enqueue("sdk.EXERCISE", listOf(b))
        assertEquals(b, q.read(q.entries().single()))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        dir.deleteRecursively()
    }

    // --- поиск ПК (A-13, A-15) --------------------------------------------------------------------------------
    @Test
    fun txtMatchesOnlyOurFingerprint() {
        assertTrue(PcLocator.matches(mapOf("proto" to "1", "fp" to fp.take(16)), fp))
        assertTrue(PcLocator.matches(mapOf("proto" to "1", "fp" to fp.take(16).uppercase()), fp))
        assertFalse(PcLocator.matches(mapOf("proto" to "1", "fp" to "cd".repeat(8)), fp))
        assertFalse(PcLocator.matches(mapOf("proto" to "2", "fp" to fp.take(16)), fp))
        assertFalse(PcLocator.matches(mapOf("proto" to "1", "fp" to fp.take(8)), fp))
        assertFalse(PcLocator.matches(mapOf("proto" to "1"), fp))
    }

    private val ok = HelloResponse(proto = 1, server = "healthbridge", name = "PC", paired = true)

    @Test
    fun lastAddressFirst() = runBlocking {
        var searched = false
        val locator = PcLocator({ _, _ -> searched = true; emptyList() }) { h, _, _ -> if (h == link.host) ok else throw IOException() }
        val r = locator.locate(link)
        assertTrue(r is Located.Found && !r.moved && r.link == link)
        assertFalse(searched)
    }

    @Test
    fun newAddressFoundByMdns() = runBlocking {
        val services = listOf(
            FoundService("192.168.1.99", 8765, mapOf("proto" to "1", "fp" to "cd".repeat(8))), // чужой ПК
            FoundService("192.168.1.42", 8765, mapOf("proto" to "1", "fp" to fp.take(16))),
        )
        val locator = PcLocator({ _, accept -> services.filter(accept) }) { h, _, _ ->
            if (h == "192.168.1.42") ok else throw IOException("connect")
        }
        val r = locator.locate(link)
        assertTrue(r is Located.Found)
        r as Located.Found
        assertTrue(r.moved)
        assertEquals("192.168.1.42", r.link.host)
        assertEquals(link.fp, r.link.fp)
        assertEquals(link.token, r.link.token)
    }

    @Test
    fun pinMismatchAtFoundAddressIsNotTrusted() = runBlocking {
        val services = listOf(FoundService("192.168.1.42", 8765, mapOf("proto" to "1", "fp" to fp.take(16))))
        val locator = PcLocator({ _, accept -> services.filter(accept) }) { _, _, _ -> throw PinMismatchException("ff") }
        val r = locator.locate(link)
        assertEquals(Located.NotFound(PcLocator.PIN_MISMATCH, mdnsSeen = 1, pinMismatch = true), r)
    }

    @Test
    fun nothingFound() = runBlocking {
        val locator = PcLocator({ _, _ -> emptyList() }) { _, _, _ -> throw IOException() }
        assertEquals(Located.NotFound(PcLocator.NOT_FOUND, mdnsSeen = 0), locator.locate(link))
        val broken = PcLocator({ _, _ -> throw IllegalStateException("nsd") }) { _, _, _ -> throw IOException() }
        assertEquals(Located.NotFound(PcLocator.NOT_FOUND), broken.locate(link))
    }

    @Test
    fun pairLinkFromQr() {
        val l = PairLink.parse("healthbridge://pair?h=192.168.0.5&p=8765&fp=$fp&k=k7m2qx9p&n=%D0%9C%D0%BE%D0%B9%20%D0%9F%D0%9A&x=1")!!
        assertEquals("192.168.0.5", l.host)
        assertEquals(fp, l.fp)
        assertEquals("K7M2QX9P", l.key)
        assertEquals("Мой ПК", l.name)
    }
}
