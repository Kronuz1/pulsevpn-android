package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.DnsMode
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.RoutingMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class SingBoxConfigGenTest {

    private val validPbk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })

    private fun sampleNode(id: String): ProxyNode = ProxyNode(
        id = id,
        subscriptionId = "sub1",
        subscriptionName = "Sub 1",
        name = "NL-1",
        protocol = Protocol.VLESS,
        server = "nl.example.com",
        port = 443,
        countryCode = "NL",
        singboxOutboundJson = JSONObject()
            .put("type", "vless")
            .put("server", "nl.example.com")
            .put("server_port", 443)
            .put("uuid", "11111111-2222-3333-4444-555555555555")
            .toString()
    )

    @Test
    fun `generates authenticated mixed inbound and ipv6 reject rules`() {
        val settings = AppSettings(
            blockIpv6Leaks = true,
            dnsMode = DnsMode.FAKEIP,
            routingMode = RoutingMode.RULE,
            mixedPort = 10808,
            clashApiPort = 19090,
            clashApiSecret = "0123456789abcdef0123456789abcdef",
            localProxyPassword = "abcdef0123456789abcdef0123456789"
        )
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "pulsevpn-test-${System.nanoTime()}")
        val raw = SingBoxConfigGen.generateMainConfig(
            settings = settings,
            poolNodes = listOf(sampleNode("n_1"), sampleNode("n_1"), sampleNode("n_2")),
            activeNodeId = "n_1",
            rulesetsDir = tmpDir,
            runtimeDir = tmpDir
        )
        val root = JSONObject(raw)

        // Mixed inbound has auth credentials
        val inbound = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("mixed", inbound.getString("type"))
        val user = inbound.getJSONArray("users").getJSONObject(0)
        assertEquals("pulse", user.getString("username"))
        assertEquals("abcdef0123456789abcdef0123456789", user.getString("password"))

        // Outbound tags are deduplicated (selector + n_1 + n_2 + direct = 4)
        val outbounds = root.getJSONArray("outbounds")
        assertEquals(4, outbounds.length())
        val selectorOutbounds = outbounds.getJSONObject(0).getJSONArray("outbounds")
        assertEquals(2, selectorOutbounds.length())

        // DNS: RU rule appears before fakeip catch-all, and AAAA is rejected
        val dnsRules = root.getJSONObject("dns").getJSONArray("rules")
        var ruIdx = -1
        var fakeipIdx = -1
        var aaaaReject = false
        for (i in 0 until dnsRules.length()) {
            val r = dnsRules.getJSONObject(i)
            if (r.optJSONArray("query_type")?.optString(0) == "AAAA" && r.optString("action") == "reject") {
                aaaaReject = true
            }
            if (r.optJSONArray("domain_suffix")?.optString(0) == ".ru") {
                ruIdx = i
            }
            if (r.optString("server") == "dns_fakeip" && r.optJSONArray("query_type")?.optString(0) == "A") {
                fakeipIdx = i
            }
        }
        assertTrue(aaaaReject)
        assertTrue(ruIdx in 0 until fakeipIdx)

        // Route rules contain ::/0 reject
        val routeRules = root.getJSONObject("route").getJSONArray("rules")
        var hasIpv6Reject = false
        for (i in 0 until routeRules.length()) {
            val r = routeRules.getJSONObject(i)
            if (r.optJSONArray("ip_cidr")?.optString(0) == "::/0" && r.optString("action") == "reject") {
                hasIpv6Reject = true
            }
        }
        assertTrue(hasIpv6Reject)
    }

    @Test
    fun `hev tunnel config includes socks5 username and password when set`() {
        val yaml = SingBoxConfigGen.generateHevTunnelConfig(10808, "pulse", "secret123")
        assertTrue(yaml.contains("port: 10808"))
        assertTrue(yaml.contains("username: 'pulse'"))
        assertTrue(yaml.contains("password: 'secret123'"))
    }

    @Test
    fun `sanitizeAndValidateOutbound rejects invalid reality key and strips garbage flow`() {
        val badReality = JSONObject()
            .put("type", "vless")
            .put("server", "example.com")
            .put("server_port", 443)
            .put("uuid", "11111111-2222-3333-4444-555555555555")
            .put("tls", JSONObject().put("enabled", true).put("reality", JSONObject().put("enabled", true).put("public_key", "not-32-bytes")))
        assertNull(SingBoxConfigGen.sanitizeAndValidateOutbound(badReality))

        val goodReality = JSONObject()
            .put("type", "vless")
            .put("server", "example.com")
            .put("server_port", 443)
            .put("uuid", "11111111-2222-3333-4444-555555555555")
            .put("flow", "xtls-rprx-direct")
            .put(
                "tls",
                JSONObject()
                    .put("enabled", true)
                    .put("server_name", "null")
                    .put("reality", JSONObject().put("enabled", true).put("public_key", validPbk).put("short_id", "zz"))
            )
        val cleaned = SingBoxConfigGen.sanitizeAndValidateOutbound(goodReality)
        assertNotNull(cleaned)
        assertTrue(!cleaned!!.has("flow"))
        assertEquals("example.com", cleaned.getJSONObject("tls").getString("server_name"))
        assertTrue(!cleaned.getJSONObject("tls").getJSONObject("reality").has("short_id"))
    }

    @Test(expected = IllegalStateException::class)
    fun `generateMainConfig fails closed when localProxyPassword is blank`() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "pulsevpn-failclosed-${System.nanoTime()}")
        SingBoxConfigGen.generateMainConfig(
            settings = AppSettings(localProxyPassword = ""),
            poolNodes = listOf(sampleNode("n_1")),
            activeNodeId = "n_1",
            rulesetsDir = tmpDir,
            runtimeDir = tmpDir
        )
    }

    @Test
    fun `generateMainConfig supports 250 candidate outbounds and satisfies selector invariant`() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "pulsevpn-250-${System.nanoTime()}")
        val nodes = (1..250).map { sampleNode("n_$it") }
        val settings = AppSettings(
            clashApiSecret = "0123456789abcdef0123456789abcdef",
            localProxyPassword = "abcdef0123456789abcdef0123456789"
        )
        val root = JSONObject(
            SingBoxConfigGen.generateMainConfig(settings, nodes, "n_42", tmpDir, tmpDir)
        )
        val selector = root.getJSONArray("outbounds").getJSONObject(0)
        val members = selector.getJSONArray("outbounds")
        assertEquals(250, members.length())
        assertEquals("n_42", selector.getString("default"))
        val memberSet = (0 until members.length()).map { members.getString(it) }.toSet()
        assertTrue("n_42" in memberSet)
        assertTrue(nodes.all { it.id in memberSet })
    }

    @Test
    fun `sanitizeAndValidateOutbound fixes single-port hysteria2 server_ports and normalizes ranges`() {
        assertEquals("20000:20000", SingBoxConfigGen.normalizePortRange("20000"))
        assertEquals("20000:30000", SingBoxConfigGen.normalizePortRange("20000-30000"))
        assertEquals("20000:30000", SingBoxConfigGen.normalizePortRange("30000:20000"))
        assertNull(SingBoxConfigGen.normalizePortRange("0"))
        assertNull(SingBoxConfigGen.normalizePortRange("bad"))

        // Single bare port "20000" in server_ports -> converted to server_port = 20000
        val singleBad = JSONObject()
            .put("type", "hysteria2")
            .put("server", "hy.example.com")
            .put("password", "secret")
            .put("server_ports", org.json.JSONArray(listOf("20000")))
        val fixedSingle = SingBoxConfigGen.sanitizeAndValidateOutbound(singleBad)
        assertNotNull(fixedSingle)
        assertTrue(!fixedSingle!!.has("server_ports"))
        assertEquals(20000, fixedSingle.getInt("server_port"))

        // Mixed single + range -> normalized to start:end and server_port removed
        val multi = JSONObject()
            .put("type", "hysteria2")
            .put("server", "hy.example.com")
            .put("server_port", 443)
            .put("password", "secret")
            .put("server_ports", org.json.JSONArray(listOf("20000", "30000-40000", "invalid")))
        val fixedMulti = SingBoxConfigGen.sanitizeAndValidateOutbound(multi)
        assertNotNull(fixedMulti)
        assertTrue(!fixedMulti!!.has("server_port"))
        val sp = fixedMulti.getJSONArray("server_ports")
        assertEquals(2, sp.length())
        assertEquals("20000:20000", sp.getString(0))
        assertEquals("30000:40000", sp.getString(1))
    }

    @Test
    fun `removeOutboundAtIndex strips failing outbound and updates selector default`() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "pulsevpn-heal-${System.nanoTime()}")
        val settings = AppSettings(
            clashApiSecret = "0123456789abcdef0123456789abcdef",
            localProxyPassword = "abcdef0123456789abcdef0123456789"
        )
        val raw = SingBoxConfigGen.generateMainConfig(
            settings,
            listOf(sampleNode("n_1"), sampleNode("n_2")),
            "n_1",
            tmpDir,
            tmpDir
        )
        val healed = SingBoxConfigGen.removeOutboundAtIndex(raw, 1)
        assertNotNull(healed)
        assertEquals("n_1", healed!!.second)
        val root = JSONObject(healed.first)
        val sel = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("n_2", sel.getString("default"))
        assertEquals(1, sel.getJSONArray("outbounds").length())
    }

    @Test
    fun `sanitizeAndValidateOutbound fixes unknown uTLS fingerprint hellosafari_16_0 and packet_encoding none`() {
        val dirty = JSONObject()
            .put("type", "vless")
            .put("server", "vpn.example.com")
            .put("server_port", 443)
            .put("uuid", "11111111-2222-3333-4444-555555555555")
            .put("packet_encoding", "none")
            .put(
                "tls",
                JSONObject()
                    .put("enabled", true)
                    .put("utls", JSONObject().put("enabled", true).put("fingerprint", "hellosafari_16_0"))
            )
        val cleaned = SingBoxConfigGen.sanitizeAndValidateOutbound(dirty)
        assertNotNull(cleaned)
        assertTrue(!cleaned!!.has("packet_encoding"))
        assertEquals("chrome", cleaned.getJSONObject("tls").getJSONObject("utls").getString("fingerprint"))

        val badTransport = JSONObject()
            .put("type", "vless")
            .put("server", "vpn.example.com")
            .put("server_port", 443)
            .put("uuid", "11111111-2222-3333-4444-555555555555")
            .put("transport", JSONObject().put("type", "xhttp"))
        assertNull(SingBoxConfigGen.sanitizeAndValidateOutbound(badTransport))
    }
}
