package io.github.maximiliandelesion.healthbridge.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.time.Instant

/** S10b: два независимых сопряжения, активное подключение и его смена (SharedPreferences на Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class S10bStoreTest {
    private object Rot : TokenCipher {
        override fun encrypt(plain: String) = "enc:" + plain.reversed()
        override fun decrypt(enc: String): String {
            require(enc.startsWith("enc:"))
            return enc.removePrefix("enc:").reversed()
        }
    }

    private lateinit var store: SyncStore
    private val pc = PcLink("192.168.1.20", 8765, "ab".repeat(32), "PC", "pc-token")
    private val server = ServerLink("https://hb.example.org", "VPS", "server-token")

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("sync", 0).edit().clear().commit()
        store = SyncStore(app, Rot)
    }

    @Test
    fun freshInstallDefaultsToServer() {
        assertEquals(ConnMode.SERVER, store.mode)
        assertNull(store.endpoint)
        assertTrue(store.cellularAllowed)
    }

    @Test
    fun installBeforeS10KeepsPc() {
        store.pc = pc // как у версии 1.1: ПК сопряжён, подключение не выбиралось
        assertEquals(ConnMode.PC, store.mode)
        assertEquals(Endpoint.Pc(pc), store.endpoint)
    }

    @Test
    fun twoPairingsAreIndependent() {
        store.pc = pc
        store.server = server
        store.mode = ConnMode.SERVER
        assertEquals(Endpoint.Server(server), store.endpoint)
        assertTrue(store.tokenEncrypted)
        store.mode = ConnMode.PC
        assertEquals(Endpoint.Pc(pc), store.endpoint)
        assertEquals(server, store.server) // переключение не стирает второе сопряжение
        store.server = null
        assertEquals(pc, store.pc)
        assertFalse(store.tokenBroken)
    }

    @Test
    fun brokenServerTokenIsReported() {
        val app = RuntimeEnvironment.getApplication()
        store.server = server
        store.mode = ConnMode.SERVER
        app.getSharedPreferences("sync", 0).edit().putString("srv.token.enc", "garbage").commit()
        assertNull(store.endpoint)
        assertTrue(store.tokenBroken)
    }

    @Test
    fun switchClearsQueueAndMarks() {
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        store.pc = pc
        store.server = server
        store.mode = ConnMode.PC
        outbox.enqueue("sdk.EXERCISE", listOf(OutBatch("b1", "dev", "2026-12-03T10:00:00+03:00")))
        store.setLastSync("sdk.EXERCISE", Instant.parse("2026-12-03T09:00:00Z"))
        store.setLastReconcile("sdk.EXERCISE", Instant.parse("2026-12-03T09:00:00Z"))
        store.recordFailure()
        assertTrue(ConnectionSwitch.needsWarning(store, outbox, ConnMode.SERVER))
        assertFalse(ConnectionSwitch.needsWarning(store, outbox, ConnMode.PC))

        ConnectionSwitch.apply(store, outbox, ConnMode.SERVER)
        assertEquals(ConnMode.SERVER, store.mode)
        assertEquals(0, outbox.size)
        assertNull(store.lastSync("sdk.EXERCISE"))
        assertNull(store.lastReconcile("sdk.EXERCISE"))
        assertEquals(0, store.failCount)
        assertEquals(pc, store.pc)
        assertEquals(Endpoint.Server(server), store.endpoint)
    }

    @Test
    fun nothingToLoseNoWarning() {
        val outbox = Outbox(Files.createTempDirectory("outbox").toFile())
        assertFalse(ConnectionSwitch.needsWarning(store, outbox, ConnMode.PC)) // сервер не сопряжён, очередь пуста
    }
}
