package io.github.maximiliandelesion.healthbridge.sync

import io.github.maximiliandelesion.healthbridge.diag.ChainBuilder
import io.github.maximiliandelesion.healthbridge.diag.EnvSnapshot
import io.github.maximiliandelesion.healthbridge.diag.HelloTrace
import io.github.maximiliandelesion.healthbridge.diag.LocateTrace
import io.github.maximiliandelesion.healthbridge.diag.SendTrace
import io.github.maximiliandelesion.healthbridge.diag.StatusTrace
import io.github.maximiliandelesion.healthbridge.diag.StepAction
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.diag.SyncTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException

/** S10b: подключение «Сервер» — QR, адрес, 429, причины ошибок связи, цепочка отладки для сервера. */
class S10bTest {
    private val fp = "ab".repeat(32)

    // --- QR-код и ручной ввод ---------------------------------------------------------------------------------

    @Test
    fun serverQrIsParsed() {
        val code = PairCode.parse(
            "healthbridge://pair?u=https%3A%2F%2Fhb.203-0-113-7.sslip.io&k=k7m2qx9p&n=%D0%A1%D0%B5%D1%80%D0%B2%D0%B5%D1%80%201&m=server",
        )
        val l = (code as PairCode.Server).link
        assertEquals("https://hb.203-0-113-7.sslip.io", l.url)
        assertEquals("K7M2QX9P", l.key)
        assertEquals("Сервер 1", l.name)
        assertEquals(ConnMode.SERVER, code.mode)
    }

    @Test
    fun serverQrRejectsHttpAndMissingUrl() {
        assertNull(PairCode.parse("healthbridge://pair?u=http%3A%2F%2Fhb.example.org&k=K7M2QX9P&m=server"))
        assertNull(PairCode.parse("healthbridge://pair?k=K7M2QX9P&m=server"))
        assertNull(PairCode.parse("https://hb.example.org"))
        // Ключа нет — код разбирается, но без ключа (экран попросит выполнить healthbridge pair ещё раз).
        assertNull((PairCode.parse("healthbridge://pair?u=https%3A%2F%2Fhb.example.org&m=server") as PairCode.Server).link.key)
    }

    @Test
    fun pcQrStillParsed() {
        val code = PairCode.parse("healthbridge://pair?h=192.168.0.5&p=8765&fp=$fp&k=k7m2qx9p&n=PC")
        assertTrue(code is PairCode.Pc)
        assertEquals(ConnMode.PC, code!!.mode)
        assertEquals("192.168.0.5", (code as PairCode.Pc).link.host)
    }

    @Test
    fun manualServerAddressIsNormalized() {
        assertEquals("https://hb.example.org", ServerPairLink.normalizeUrl("hb.example.org"))
        assertEquals("https://hb.example.org", ServerPairLink.normalizeUrl("  https://HB.Example.org/mcp/  "))
        assertEquals("https://hb.example.org", ServerPairLink.normalizeUrl("https://hb.example.org:443"))
        assertEquals("https://hb.example.org:8443", ServerPairLink.normalizeUrl("https://hb.example.org:8443/"))
        assertNull(ServerPairLink.normalizeUrl("http://hb.example.org"))
        assertNull(ServerPairLink.normalizeUrl("ftp://hb.example.org"))
        assertNull(ServerPairLink.normalizeUrl("https://user@hb.example.org"))
        assertNull(ServerPairLink.normalizeUrl(""))
    }

    @Test
    fun serverEndpointLabelAndHost() {
        val e = Endpoint.Server(ServerLink("https://hb.example.org", "VPS", "t"))
        assertTrue(e.isServer)
        assertEquals("hb.example.org", e.link.host)
        assertEquals("VPS (https://hb.example.org)", e.label)
        assertFalse(Endpoint.Pc(PcLink("192.168.1.2", 8765, fp, null, "t")).isServer)
    }

    // --- 429 и причины ошибок --------------------------------------------------------------------------------

    @Test
    fun rateLimitedIsRetriedLikeServerError() {
        assertTrue(PcClient.retryable(429))
        assertTrue(PcClient.retryable(500))
        assertTrue(PcClient.retryable(503))
        assertFalse(PcClient.retryable(401))
        assertFalse(PcClient.retryable(413))
        assertFalse(PcClient.retryable(422))
    }

    @Test
    fun mcpProbeCodes() {
        assertTrue(PcClient.mcpAlive(401))
        assertTrue(PcClient.mcpAlive(405))
        assertFalse(PcClient.mcpAlive(200))
        assertFalse(PcClient.mcpAlive(404))
        assertFalse(PcClient.mcpAlive(502))
        assertFalse(PcClient.mcpAlive(0))
    }

    @Test
    fun serverFailuresAreClassified() {
        assertEquals("dns", ServerLocator.classify(UnknownHostException("hb")).kind)
        assertEquals("tls", ServerLocator.classify(SSLHandshakeException("chain")).kind)
        assertEquals("timeout", ServerLocator.classify(SocketTimeoutException()).kind)
        val rl = ServerLocator.classify(PcHttpException(429, "rate_limited", ""))
        assertEquals("rate_limited", rl.kind)
        assertEquals(429, rl.http)
        val bad = ServerLocator.classify(PcHttpException(502, "http_502", ""))
        assertEquals("http", bad.kind)
        assertTrue(bad.reason.contains("502"))
    }

    @Test
    fun serverLocatorGoesStraightToHello() {
        val link = ServerLink("https://hb.example.org", "VPS", "t")
        val ok = ServerLocator { HelloResponse(proto = 1, name = "VPS", paired = true, mode = "server") }.locate(link)
        assertEquals("server", (ok as ServerLocated.Found).hello.mode)
        val down = ServerLocator { throw UnknownHostException("hb.example.org") }.locate(link)
        assertEquals(ServerLocator.DNS, (down as ServerLocated.NotFound).reason)
    }

    @Test
    fun stopTextsByMode() {
        assertEquals(SyncEngine.STOP_NETWORK_SERVER, SyncEngine.stopNetwork(true))
        assertEquals(SyncEngine.STOP_NETWORK, SyncEngine.stopNetwork(false))
        assertTrue(SyncEngine.isUnauthorized(SyncEngine.stopUnauthorized(true)))
        assertTrue(SyncEngine.isUnauthorized(SyncEngine.STOP_UNAUTHORIZED))
        assertFalse(SyncEngine.isUnauthorized(SyncEngine.STOP_NETWORK_SERVER))
    }

    // --- цепочка отладки для сервера ---------------------------------------------------------------------------

    private val now = Instant.parse("2026-12-03T12:00:00Z").toEpochMilli()
    private val env = EnvSnapshot(now, wifi = true, shealthVersion = "6.30", sdkGranted = 15, hcGranted = 10, hcTotal = 12,
        mode = "server", serverUrl = "https://hb.example.org")
    private val hello = HelloTrace(1, "1.2.0", "VPS", true, listOf("deleted", "present", "dry_run"), "server")

    private fun check(locate: LocateTrace, status: StatusTrace? = null, h: HelloTrace? = hello) =
        SyncTrace("check", now - 10_000, finishedMs = now - 9_000, locate = locate, hello = if (locate.ok) h else null,
            status = status, mode = "server")

    private val okLocate = LocateTrace(true, "https://hb.example.org", null, "server", ms = 240)
    private val okStatus = StatusTrace(ok = true, version = "1.2.0", dbOk = true, dbRecords = 10, mcpInstalled = true,
        mcpLastCallAt = "2026-12-03T11:00:00+03:00", mcpProbe = 401)

    @Test
    fun serverChainTitlesAndAllOk() {
        val steps = ChainBuilder.build(env, check(okLocate, okStatus))
        assertEquals(ChainBuilder.SERVER_TITLES, steps.map { it.title })
        assertEquals("Сеть", steps[0].title)
        assertEquals("Адрес сервера", steps[4].title)
        assertEquals("MCP на сервере", steps[9].title)
        for (n in listOf(0, 4, 5, 9)) assertEquals("шаг ${n + 1}", StepStatus.OK, steps[n].status)
        assertTrue(steps[5].detail.contains("сертификат проверен системой"))
    }

    @Test
    fun serverNetworkStep() {
        assertEquals(StepStatus.OK, ChainBuilder.build(env.copy(wifi = false, cellular = true, unmetered = false), null)[0].status)
        val noCell = ChainBuilder.build(env.copy(wifi = false, cellular = true, unmetered = false, cellularAllowed = false), null)[0]
        assertEquals(StepStatus.WARN, noCell.status)
        assertTrue(noCell.hint!!.contains("Через мобильный интернет"))
        val none = ChainBuilder.build(env.copy(wifi = false, noNetwork = true), null)[0]
        assertEquals(StepStatus.ERROR, none.status)
        // Серверу разрешение «локальная сеть» не нужно.
        val lan = ChainBuilder.build(env.copy(localNetworkOk = false), null)[1]
        assertFalse(lan.detail.contains("локальная сеть"))
        assertTrue(lan.status != StepStatus.ERROR)
    }

    @Test
    fun serverNotPairedAndUnreachable() {
        val unpaired = ChainBuilder.build(env.copy(paired = false), null)[4]
        assertEquals(StepStatus.ERROR, unpaired.status)
        assertEquals(StepAction.PAIR, unpaired.action)
        assertTrue(unpaired.hint!!.contains("healthbridge pair"))
        val dns = ChainBuilder.build(env, check(LocateTrace(false, "https://hb.example.org", null, "server", reason = ServerLocator.DNS, kind = "dns")))
        assertEquals(StepStatus.ERROR, dns[4].status)
        assertTrue(dns[4].detail.contains("DNS"))
        assertEquals(StepStatus.SKIPPED, dns[5].status)
        assertEquals("Проверить сервер", dns[4].action!!.title(true))
        val tls = ChainBuilder.build(env, check(LocateTrace(false, "https://hb.example.org", null, "server", reason = ServerLocator.TLS, kind = "tls")))
        assertEquals(StepStatus.WARN, tls[4].status)
        assertEquals(StepStatus.ERROR, tls[5].status)
    }

    @Test
    fun serverRevokedAndUnauthorizedSend() {
        val revoked = ChainBuilder.build(env, check(okLocate, h = hello.copy(paired = false)))[5]
        assertEquals(StepStatus.ERROR, revoked.status)
        assertEquals(StepAction.PAIR, revoked.action)
        val t = SyncTrace("sync", now - 10_000, finishedMs = now, locate = okLocate, hello = hello, mode = "server",
            send = SendTrace(stopped = SyncEngine.STOP_UNAUTHORIZED_SERVER, lastHttp = 401))
        val s8 = ChainBuilder.build(env, t)[7]
        assertEquals(StepStatus.ERROR, s8.status)
        assertTrue(s8.problem!!.startsWith("Сервер не узнаёт"))
        val pcMode = ChainBuilder.build(env, check(okLocate, okStatus, hello.copy(mode = "pc")))[5]
        assertEquals(StepStatus.WARN, pcMode.status)
    }

    @Test
    fun serverMcpStep() {
        fun s10(st: StatusTrace) = ChainBuilder.build(env, check(okLocate, st))[9]
        assertEquals(StepStatus.ERROR, s10(okStatus.copy(mcpProbe = 404)).status)
        assertEquals(StepStatus.ERROR, s10(okStatus.copy(mcpProbe = 502)).status)
        assertEquals(StepStatus.ERROR, s10(okStatus.copy(mcpProbe = 0)).status)
        val noPassword = s10(okStatus.copy(mcpInstalled = false))
        assertEquals(StepStatus.ERROR, noPassword.status)
        assertTrue(noPassword.hint!!.contains("set-owner-password"))
        assertEquals(StepStatus.WARN, s10(okStatus.copy(mcpProbe = 200)).status)
        val never = s10(okStatus.copy(mcpLastCallAt = null))
        assertEquals(StepStatus.WARN, never.status)
        assertTrue(never.hint!!.contains("https://hb.example.org/mcp"))
        assertEquals(StepStatus.SKIPPED, ChainBuilder.build(env, check(okLocate, null))[9].status)
    }

    @Test
    fun traceOfOtherConnectionIsNotShown() {
        val pcTrace = check(LocateTrace(true, "192.168.1.20", 8765, "last"), okStatus).copy(mode = null)
        val steps = ChainBuilder.build(env, pcTrace)
        assertEquals(StepStatus.WAITING, steps[4].status)
        assertEquals(StepStatus.WAITING, steps[9].status)
        assertEquals(StepStatus.WAITING, ChainBuilder.banner(steps, env, pcTrace).status)
        // Для ПК трасса без mode — своя.
        val pcEnv = env.copy(mode = "pc")
        assertNotNull(ChainBuilder.forMode(pcTrace, pcEnv))
    }
}
