package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.AutoSelectSettings
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutoSelectorTest {

    private fun node(
        id: String,
        alive: Boolean = true,
        score: Float = 100f,
        latencyMs: Int? = 80,
        p50Ms: Int? = latencyMs,
        p90Ms: Int? = latencyMs,
        lossRate: Float = 0f,
        failStreak: Int = 0,
        pinned: Boolean = false,
        cooldownUntil: Long? = null,
        lastTested: Long? = 1_000L
    ) = ProxyNode(
        id = id,
        subscriptionId = "sub1",
        subscriptionName = "Sub 1",
        name = id,
        protocol = Protocol.VLESS,
        server = "$id.example.com",
        port = 443,
        singboxOutboundJson = "{}",
        alive = alive,
        latencyMs = latencyMs,
        p50Ms = p50Ms,
        p90Ms = p90Ms,
        lossRate = lossRate,
        successRate = 1f - lossRate,
        score = score,
        failStreak = failStreak,
        pinned = pinned,
        cooldownUntil = cooldownUntil,
        lastTested = lastTested
    )

    @Test
    fun `computeScore is monotonic in latency jitter and failure penalty`() {
        val fast = AutoSelector.computeScore(40, 2, 1.0f)
        val slower = AutoSelector.computeScore(120, 2, 1.0f)
        val jittery = AutoSelector.computeScore(40, 50, 1.0f)
        val flaky = AutoSelector.computeScore(40, 2, 0.5f)
        assertTrue(fast < slower)
        assertTrue(fast < jittery)
        assertTrue(fast < flaky)
    }

    @Test
    fun `score uses p90 tail not minimum of samples`() {
        val stats = NodeMetricsStore.statsFromSamples("n1", listOf(40, 40, 400), listOf(true, true, true))
        assertEquals(40, stats.p50)
        assertEquals(400, stats.p90)
        assertTrue(NodeMetricsStore.computeScore(stats) > 400f)
    }

    @Test
    fun `NodeMetricsStore ring buffer enforces window sizes`() {
        val store = NodeMetricsStore()
        repeat(15) { i ->
            store.record("n1", ok = i % 5 != 0, latencyMs = 50 + i * 5)
        }
        val stats = store.getOrFallback(node("n1"))
        assertEquals(NodeMetricsStore.OUTCOME_WINDOW, stats.attempts)
        assertTrue(stats.lossRate in 0.19f..0.21f)
    }

    @Test
    fun `switches only after full hysteresis streak and respects 90s cooldown`() {
        val evaluator = SwitchEvaluator()
        val settings = AppSettings(
            autoSelectEnabled = true,
            autoSelect = AutoSelectSettings(hysteresisMs = 100, hysteresisStreak = 2, failoverThreshold = 2)
        )
        val active = node("nA", alive = true, score = 300f, latencyMs = 300, p50Ms = 300, p90Ms = 320)
        val faster = node("nB", alive = true, score = 50f, latencyMs = 50, p50Ms = 50, p90Ms = 60)
        val pool = listOf(faster, active)

        // Within 90s cooldown -> always Keep for healthy active node
        assertEquals(
            AutoSelector.EvalDecision.Keep,
            evaluator.decideSwitch(settings, active, pool, nowSec = 1050, lastSwitchAtSec = 1000)
        )
        evaluator.reset()

        // After cooldown: 1st confirmation -> Keep, 2nd confirmation -> Switch (closeConnections = false)
        assertEquals(
            AutoSelector.EvalDecision.Keep,
            evaluator.decideSwitch(settings, active, pool, nowSec = 2000, lastSwitchAtSec = 1000)
        )
        val second = evaluator.decideSwitch(settings, active, pool, nowSec = 2030, lastSwitchAtSec = 1000)
        assertTrue(second is AutoSelector.EvalDecision.Switch)
        assertFalse((second as AutoSelector.EvalDecision.Switch).closeConnections)
        assertEquals("nB", second.node.id)
    }

    @Test
    fun `UpgradePolicy blocks flap during cooldown, active UDP, worse loss, or single confirmation, but rescues severe degradation immediately`() {
        val active = NodeStats("nA", p50 = 300, p90 = 320, lossRate = 0.0f, attempts = 10)
        val degraded = NodeStats("nA", p50 = 1200, p90 = 1800, lossRate = 0.4f, attempts = 10)
        val better = NodeStats("nB", p50 = 50, p90 = 60, lossRate = 0.0f, attempts = 10)
        val lossy = NodeStats("nC", p50 = 30, p90 = 40, lossRate = 0.15f, attempts = 10)

        assertTrue(UpgradePolicy.shouldUpgrade(active, better, 1050, 1000, false, false, 2) is UpgradeDecision.Keep)
        assertTrue(UpgradePolicy.shouldUpgrade(active, better, 2000, 1000, false, true, 2) is UpgradeDecision.Defer)
        assertTrue(UpgradePolicy.shouldUpgrade(active, better, 2000, 1000, false, false, 1) is UpgradeDecision.Keep)
        assertTrue(UpgradePolicy.shouldUpgrade(active, lossy, 2000, 1000, false, false, 2) is UpgradeDecision.Keep)
        assertTrue(UpgradePolicy.shouldUpgrade(active, better, 2000, 1000, true, false, 2) is UpgradeDecision.Keep)

        // Severe degradation bypasses cooldown & UDP deferral immediately!
        val rescue = UpgradePolicy.shouldUpgrade(degraded, better, 1010, 1000, false, true, 1)
        assertTrue(rescue is UpgradeDecision.Switch)
        assertTrue((rescue as UpgradeDecision.Switch).closeConnections)

        val ok = UpgradePolicy.shouldUpgrade(active, better, 2000, 1000, false, false, 2)
        assertTrue(ok is UpgradeDecision.Switch)
        assertEquals("nB", (ok as UpgradeDecision.Switch).nodeId)
    }

    @Test
    fun `failover triggers when active dies, closes dead connections, and reports PoolExhausted if none alive`() {
        val evaluator = SwitchEvaluator()
        val settings = AppSettings(autoSelect = AutoSelectSettings(failoverThreshold = 2))
        val deadA = node("nA", alive = false, score = 99999f, failStreak = 2)
        val backupB = node("nB", alive = true, score = 70f)

        val sw = evaluator.decideSwitch(settings, deadA, listOf(backupB, deadA))
        assertTrue(sw is AutoSelector.EvalDecision.Switch)
        assertTrue((sw as AutoSelector.EvalDecision.Switch).closeConnections)
        assertEquals("nB", sw.node.id)

        val deadB = node("nB", alive = false, score = 99999f, failStreak = 2)
        val exhausted = evaluator.decideSwitch(settings, deadA, listOf(deadA, deadB))
        assertEquals(AutoSelector.EvalDecision.PoolExhausted, exhausted)
    }

    @Test
    fun `pickInstantCandidate works on cold empty-metrics DB and prefers lastGoodNode`() {
        val settings = AppSettings()
        val coldNodes = listOf(
            node("cold1", alive = false, latencyMs = null, lastTested = null),
            node("cold2", alive = false, latencyMs = null, lastTested = null, pinned = true)
        )
        // Cold DB -> picks pinned node immediately with zero network
        val pickedCold = AutoSelector.pickInstantCandidateFromList(coldNodes, settings, null, nowSec = 5000)
        assertNotNull(pickedCold)
        assertEquals("cold2", pickedCold!!.id)

        // With lastGoodNode alive -> prefers lastGoodNode
        val warmNodes = listOf(
            node("n1", alive = true, latencyMs = 40, lastTested = 4900),
            node("n2", alive = true, latencyMs = 60, lastTested = 4900)
        )
        val pickedLastGood = AutoSelector.pickInstantCandidateFromList(warmNodes, settings, "n2", nowSec = 5000)
        assertEquals("n2", pickedLastGood?.id)

        // All nodes in cooldown -> still returns a node (cooldown never blocks instant connect)
        val allCd = listOf(node("cd1", alive = false, cooldownUntil = 99999))
        assertEquals("cd1", AutoSelector.pickInstantCandidateFromList(allCd, settings, null, nowSec = 5000)?.id)
    }

    @Test
    fun `pickStandby prefers alive non-skipped backup and never picks dead nodes`() {
        val backups = listOf(
            node("b1", alive = true),
            node("b2", alive = true),
            node("b3", alive = false)
        )
        assertEquals("b2", AutoSelector.pickStandby(backups, activeId = "active", skippedIds = setOf("b1"))?.id)
        assertEquals("b1", AutoSelector.pickStandby(backups, activeId = "active", skippedIds = emptySet())?.id)
        assertEquals(null, AutoSelector.pickStandby(listOf(node("dead", alive = false)), activeId = "active"))
    }

    @Test
    fun `shouldTriggerL0Failover catches consecutive fails, flapping 50pct loss, and slow zombie nodes`() {
        assertFalse(AutoSelector.shouldTriggerL0Failover(1, 2, listOf(true, true, false), 0))
        assertTrue(AutoSelector.shouldTriggerL0Failover(2, 2, listOf(true, false, false), 0))
        // Flapping: fail-ok-fail-ok-fail -> consecutiveFails=0 or 1, still triggers!
        assertTrue(AutoSelector.shouldTriggerL0Failover(0, 2, listOf(false, true, false, false, true), 0))
        // Slow zombie: 3 consecutive >1800ms
        assertTrue(AutoSelector.shouldTriggerL0Failover(0, 2, listOf(true, true, true), 3))
    }

    @Test
    fun `RollingFileLogger and ProbeRecorder redact URLs and write to disk`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "pulse-logs-${System.nanoTime()}")
        try {
            val logger = RollingFileLogger(dir)
            logger.append(1000, "info", "test", "fetching https://sub.example.com/api?token=secret123")
            val tail = logger.readTail()
            assertFalse(tail.contains("secret123"))
            assertTrue(tail.contains("token=***"))

            val rec = ProbeRecorder(dir)
            rec.record("n1", "http://cp.cloudflare.com/generate_204", true, 55, "L0_keepalive")
            val trace = File(dir, "probe_trace.jsonl").readText()
            assertTrue(trace.contains("\"n\":\"n1\""))
            assertTrue(trace.contains("\"ms\":55"))
            assertTrue(trace.contains("\"l\":\"L0_keepalive\""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `respects pinned node and manualChoiceActive`() {
        val evaluator = SwitchEvaluator()
        val settings = AppSettings(autoSelect = AutoSelectSettings(hysteresisMs = 50, hysteresisStreak = 2))
        val pinnedA = node("nA", alive = true, score = 500f, latencyMs = 500, p50Ms = 500, p90Ms = 520, pinned = true)
        val fastB = node("nB", alive = true, score = 30f, latencyMs = 30, p50Ms = 30, p90Ms = 40)

        assertEquals(AutoSelector.EvalDecision.Keep, evaluator.decideSwitch(settings, pinnedA, listOf(fastB, pinnedA)))
        assertEquals(
            AutoSelector.EvalDecision.Keep,
            evaluator.decideSwitch(settings, pinnedA.copy(pinned = false), listOf(fastB, pinnedA.copy(pinned = false)), manualChoiceActive = true)
        )
    }

    @Test
    fun `normalizeProbeUrl upgrades legacy connectivity URLs to Telegram and secondary to YouTube`() {
        assertEquals(
            "https://api.telegram.org/",
            AutoSelector.normalizeProbeUrl("https://cp.cloudflare.com/generate_204")
        )
        assertEquals(
            "https://api.telegram.org/",
            AutoSelector.normalizeProbeUrl("http://cp.cloudflare.com/generate_204")
        )
        assertEquals(
            "https://api.telegram.org/",
            AutoSelector.normalizeProbeUrl("https://www.gstatic.com/generate_204")
        )
        assertEquals(
            "https://custom.example/probe",
            AutoSelector.normalizeProbeUrl("https://custom.example/probe")
        )
        assertEquals(
            "https://www.youtube.com/generate_204",
            AutoSelector.normalizeSecondaryProbeUrl("http://www.gstatic.com/generate_204")
        )
        assertEquals(
            "https://www.youtube.com/generate_204",
            AutoSelector.normalizeSecondaryProbeUrl("")
        )
    }

    @Test
    fun `isNonBypassAutoNode filters RU bank relays and YT-TG broken nodes while keeping cascades`() {
        val brokenRu = node("n_ru_bad", alive = true, score = 50f).copy(
            name = "🇷🇺+1093ms+·+YT✕+TG✕+GPT✕+GEM✓",
            countryCode = "RU"
        )
        val bankRelay = node("n_bank", alive = true, score = 40f).copy(
            name = "❤️‍🩹 Резервный доступ (банки)",
            countryCode = "RU"
        )
        val cascadeRu = node("n_cascade", alive = true, score = 60f).copy(
            name = "🇷🇺→🇳🇱 Нидерланды | 🔗 Каскад [#РКП]",
            countryCode = "RU"
        )
        val normalDe = node("n_de", alive = true, score = 70f).copy(
            name = "🇩🇪 Германия 01",
            countryCode = "DE"
        )
        val pinnedRu = brokenRu.copy(pinned = true)

        assertTrue(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(brokenRu, emptyList()))
        assertTrue(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(bankRelay, emptyList()))
        assertFalse(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(cascadeRu, emptyList()))
        assertFalse(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(normalDe, emptyList()))
        assertFalse(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(pinnedRu, emptyList()))
        assertFalse(dev.pulsevpn.android.data.Parsers.isNonBypassAutoNode(brokenRu.copy(name = "🇷🇺 Москва"), listOf("RU")))
    }

    @Test
    fun `ServiceChecker prefers allOk node, rejects YouTube 403 and geo-block 451, and tolerates TikTok WAF 403`() {
        val specs = ServiceChecker.resolveSpecs(listOf("youtube", "telegram", "tiktok", "unknown"))
        assertEquals(3, specs.size)
        val ytSpec = specs.first { it.id == "youtube" }
        assertTrue(ServiceChecker.isAcceptableHttpCode(ytSpec, 204))
        assertTrue(ServiceChecker.isAcceptableHttpCode(ytSpec, 200))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ytSpec, 403))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ytSpec, 451))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ytSpec, 502))

        val ttSpec = specs.first { it.id == "tiktok" }
        assertTrue(ttSpec.url.contains("tiktokv.com"))
        assertTrue(ServiceChecker.isAcceptableHttpCode(ttSpec, 200))
        assertTrue(ServiceChecker.isAcceptableHttpCode(ttSpec, 403))
        assertTrue(ServiceChecker.isAcceptableHttpCode(ttSpec, 404))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ttSpec, 451))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ttSpec, 502))
        assertFalse(ServiceChecker.isAcceptableHttpCode(ttSpec, 503))

        val fastPartial = dev.pulsevpn.android.model.NodeServiceReport(
            nodeId = "fast_blocked_tiktok",
            results = listOf(
                dev.pulsevpn.android.model.ServiceProbeResult("youtube", "YouTube", true, 30),
                dev.pulsevpn.android.model.ServiceProbeResult("telegram", "Telegram", true, 25),
                dev.pulsevpn.android.model.ServiceProbeResult("tiktok", "TikTok", false, null, 451)
            ),
            checkedAtSec = 1000
        )
        val slowerAllOk = dev.pulsevpn.android.model.NodeServiceReport(
            nodeId = "all_services_ok",
            results = listOf(
                dev.pulsevpn.android.model.ServiceProbeResult("youtube", "YouTube", true, 90),
                dev.pulsevpn.android.model.ServiceProbeResult("telegram", "Telegram", true, 80),
                dev.pulsevpn.android.model.ServiceProbeResult("tiktok", "TikTok", true, 110)
            ),
            checkedAtSec = 1000
        )
        val winner = ServiceChecker.pickBestByServiceReports(listOf(fastPartial, slowerAllOk))
        assertEquals("all_services_ok", winner?.nodeId)
        assertTrue(winner!!.allOk)
        assertEquals(listOf("TikTok"), fastPartial.failedLabels)
    }

    @Test
    fun `sanitizeAndValidateOutbound rejects loopback and unspecified dummy server hosts`() {
        for (badHost in listOf("127.0.0.0", "127.0.0.1", "0.0.0.0", "localhost", "::1", "::")) {
            val ob = org.json.JSONObject()
                .put("type", "vless")
                .put("server", badHost)
                .put("server_port", 443)
                .put("uuid", "11111111-1111-1111-1111-111111111111")
            assertEquals(null, SingBoxConfigGen.sanitizeAndValidateOutbound(ob))
        }
        val good = org.json.JSONObject()
            .put("type", "vless")
            .put("server", "1.2.3.4")
            .put("server_port", 443)
            .put("uuid", "11111111-1111-1111-1111-111111111111")
        assertNotNull(SingBoxConfigGen.sanitizeAndValidateOutbound(good))
    }

    @Test
    fun `ServiceChecker isCachedZeroServices detects 0-of-N bank relay nodes with extended penalty TTL`() {
        ServiceChecker.invalidate()
        val req = listOf("youtube", "telegram", "tiktok")
        val bankRelay = dev.pulsevpn.android.model.NodeServiceReport(
            nodeId = "n_bank_relay",
            results = listOf(
                dev.pulsevpn.android.model.ServiceProbeResult("youtube", "YouTube", false),
                dev.pulsevpn.android.model.ServiceProbeResult("telegram", "Telegram", false),
                dev.pulsevpn.android.model.ServiceProbeResult("tiktok", "TikTok", false)
            ),
            checkedAtSec = 1_000L
        )
        val okNode = dev.pulsevpn.android.model.NodeServiceReport(
            nodeId = "n_ok_node",
            results = listOf(
                dev.pulsevpn.android.model.ServiceProbeResult("youtube", "YouTube", true, 120),
                dev.pulsevpn.android.model.ServiceProbeResult("telegram", "Telegram", false),
                dev.pulsevpn.android.model.ServiceProbeResult("tiktok", "TikTok", false)
            ),
            checkedAtSec = 1_000L
        )
        ServiceChecker.putCachedReportForTest(bankRelay)
        ServiceChecker.putCachedReportForTest(okNode)

        assertTrue(ServiceChecker.isCachedZeroServices("n_bank_relay", req, nowSec = 1_250L))
        assertFalse(ServiceChecker.isCachedZeroServices("n_bank_relay", req, nowSec = 1_350L))
        assertFalse(ServiceChecker.isCachedZeroServices("n_ok_node", req, nowSec = 1_050L))
        ServiceChecker.invalidate()
    }

    @Test
    fun `ActiveErrorBurstDetector wakes L0 on timeout bursts, triggers failover on EOF storm, and ignores switch teardown`() {
        val det = ActiveErrorBurstDetector(windowMs = 15_000L, wakeThreshold = 5, eofFailoverThreshold = 8)
        val closedLine = "connection: open connection to a.com:443 using outbound/vless[n_act]: read tcp 10.0.0.1->1.2.3.4: use of closed network connection"
        val cancelLine = "connection: listen packet connection using outbound/vless[n_act]: context canceled"
        val otherNodeLine = "connection: open connection to a.com:443 using outbound/vless[n_other]: EOF"
        val timeoutLine = "connection: open connection to instagram.com:443 using outbound/vless[n_act]: context deadline exceeded"
        val eofLine = "connection: open connection to instagram.com:443 using outbound/vless[n_act]: EOF"

        // Switch teardown / other nodes never trigger
        repeat(10) { i ->
            assertEquals(TrafficErrorSignal.NONE, det.onSingBoxLine(closedLine, "n_act", 10_000L + i * 100L))
            assertEquals(TrafficErrorSignal.NONE, det.onSingBoxLine(cancelLine, "n_act", 10_000L + i * 100L))
            assertEquals(TrafficErrorSignal.NONE, det.onSingBoxLine(otherNodeLine, "n_act", 10_000L + i * 100L))
        }

        // 5 real timeouts in 15s -> WAKE_L0 on 5th
        for (i in 0 until 4) {
            assertEquals(TrafficErrorSignal.NONE, det.onSingBoxLine(timeoutLine, "n_act", 20_000L + i * 200L))
        }
        assertEquals(TrafficErrorSignal.WAKE_L0, det.onSingBoxLine(timeoutLine, "n_act", 21_000L))

        // 8 real EOFs on active node -> FAILOVER_EOF_BURST
        det.reset("n_eof")
        var failoverHits = 0
        for (i in 0 until 8) {
            val sig = det.onSingBoxLine(eofLine.replace("n_act", "n_eof"), "n_eof", 40_000L + i * 300L)
            if (sig == TrafficErrorSignal.FAILOVER_EOF_BURST) failoverHits++
        }
        assertEquals(1, failoverHits)
    }

    @Test
    fun `computeSubscriptionHealth ranks working 3-of-3 subscriptions above dead and 0-of-3 bank-relay subs`() {
        val now = 10_000L
        val goodNodes = listOf(
            node("g1", alive = true, lastTested = now - 60).copy(subscriptionId = "sub_good"),
            node("g2", alive = true, lastTested = now - 120).copy(subscriptionId = "sub_good"),
            node("g3", alive = false, lastTested = now - 120).copy(subscriptionId = "sub_good")
        )
        val deadNodes = (1..10).map { i ->
            node("d$i", alive = false, lastTested = now - 60).copy(subscriptionId = "sub_dead")
        }
        val bankNodes = listOf(
            node("b1", alive = true, lastTested = now - 30).copy(subscriptionId = "sub_bank")
        )
        val freshUntested = listOf(
            node("u1", alive = false, lastTested = null).copy(subscriptionId = "sub_new")
        )

        val health = AutoSelector.computeSubscriptionHealth(
            nodes = goodNodes + deadNodes + bankNodes + freshUntested,
            nowSec = now,
            passingServiceNodeIds = setOf("g1"),
            zeroServiceNodeIds = setOf("b1")
        )
        assertTrue(health["sub_good"]!! > health["sub_bank"]!!)
        assertTrue(health["sub_good"]!! > health["sub_new"]!!)
        assertTrue(health["sub_new"]!! > health["sub_dead"]!!)
    }

    @Test
    fun `ServiceChecker isCachedPassingServices recognizes majority-OK hot standby reports`() {
        ServiceChecker.invalidate()
        val req = listOf("youtube", "telegram", "tiktok")
        val hotStandby = dev.pulsevpn.android.model.NodeServiceReport(
            nodeId = "n_standby",
            results = listOf(
                dev.pulsevpn.android.model.ServiceProbeResult("youtube", "YouTube", true, 140),
                dev.pulsevpn.android.model.ServiceProbeResult("telegram", "Telegram", true, 120),
                dev.pulsevpn.android.model.ServiceProbeResult("tiktok", "TikTok", false)
            ),
            checkedAtSec = 2_000L
        )
        ServiceChecker.putCachedReportForTest(hotStandby)
        assertTrue(ServiceChecker.isCachedPassingServices("n_standby", req, nowSec = 2_100L))
        assertTrue("n_standby" in ServiceChecker.getCachedPassingNodeIds(req, nowSec = 2_100L))
        assertFalse(ServiceChecker.isCachedPassingServices("n_standby", req, nowSec = 2_250L))
        ServiceChecker.invalidate()
    }
}
