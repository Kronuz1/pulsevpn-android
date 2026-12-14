package dev.pulsevpn.android.data

import dev.pulsevpn.android.model.Protocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ParsersTest {

    private val validPbk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })

    @Test
    fun `parses VLESS with spaces and emoji in fragment`() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@nl1.example.com:443?security=reality&sni=google.com&pbk=$validPbk&sid=aabb&fp=chrome&flow=xtls-rprx-vision-udp443#🇳🇱 NL-1 (премиум) +Fast"
        val nodes = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1")
        assertEquals(1, nodes.size)
        val n = nodes.first()
        assertEquals(Protocol.VLESS, n.protocol)
        assertEquals("nl1.example.com", n.server)
        assertEquals(443, n.port)
        assertEquals("🇳🇱 NL-1 (премиум) +Fast", n.name)
        assertEquals("NL", n.countryCode)
        val ob = JSONObject(n.singboxOutboundJson)
        assertEquals("xtls-rprx-vision", ob.getString("flow"))
        assertEquals(validPbk, ob.getJSONObject("tls").getJSONObject("reality").getString("public_key"))
    }

    @Test
    fun `parses Hysteria2 with at-sign and colon in password and spaces in fragment`() {
        val uri = "hysteria2://user:p@ss:123+4@hy.example.com:8443/?sni=hy.example.com&insecure=1#🇩🇪 Germany Fast"
        val nodes = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1")
        assertEquals(1, nodes.size)
        val n = nodes.first()
        assertEquals(Protocol.HYSTERIA2, n.protocol)
        assertEquals("hy.example.com", n.server)
        assertEquals(8443, n.port)
        assertEquals("DE", n.countryCode)
        assertEquals("user:p@ss:123+4", JSONObject(n.singboxOutboundJson).getString("password"))
    }

    @Test
    fun `parses Hysteria2 single mport without invalid server_ports range`() {
        val uriSingle = "hysteria2://pass@hy.example.com:443?mport=20000#HY2 Single"
        val obSingle = JSONObject(Parsers.parseSubscriptionPayload(uriSingle, "sub1", "Sub 1").first().singboxOutboundJson)
        assertFalse(obSingle.has("server_ports"))
        assertEquals(20000, obSingle.getInt("server_port"))

        val uriRange = "hysteria2://pass@hy.example.com:443?mport=20000,30000-40000#HY2 Multi"
        val obRange = JSONObject(Parsers.parseSubscriptionPayload(uriRange, "sub1", "Sub 1").first().singboxOutboundJson)
        assertEquals("20000:20000", obRange.getJSONArray("server_ports").getString(0))
        assertEquals("30000:40000", obRange.getJSONArray("server_ports").getString(1))
    }

    @Test
    fun `parses Trojan with IPv6 host and missing port`() {
        val uri = "trojan://p@ssword@[2001:db8::1]?sni=example.org#🇫🇮 Finland IPv6"
        val nodes = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1")
        assertEquals(1, nodes.size)
        val n = nodes.first()
        assertEquals(Protocol.TROJAN, n.protocol)
        assertEquals("2001:db8::1", n.server)
        assertEquals(443, n.port)
        assertEquals("p@ssword", JSONObject(n.singboxOutboundJson).getString("password"))
        assertEquals("FI", n.countryCode)
    }

    @Test
    fun `parses TUIC with colon and at-sign in password and IPv6`() {
        val uri = "tuic://11111111-2222-3333-4444-555555555555:my:p@ss@[2001:db8::2]:8443?congestion_control=bbr&sni=tuic.test#🇸🇪 Stockholm"
        val nodes = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1")
        assertEquals(1, nodes.size)
        val n = nodes.first()
        assertEquals(Protocol.TUIC, n.protocol)
        assertEquals("2001:db8::2", n.server)
        assertEquals(8443, n.port)
        val ob = JSONObject(n.singboxOutboundJson)
        assertEquals("11111111-2222-3333-4444-555555555555", ob.getString("uuid"))
        assertEquals("my:p@ss", ob.getString("password"))
    }

    @Test
    fun `parses Shadowsocks SIP002 and legacy Base64`() {
        val creds = Base64.getUrlEncoder().withoutPadding().encodeToString("aes-256-gcm:secretPass".toByteArray())
        val sip = "ss://$creds@ss1.example.com:8388#🇺🇸 US-1"
        val legacy = "ss://" + Base64.getEncoder().encodeToString("chacha20-ietf-poly1305:pw123@ss2.example.com:9000".toByteArray()) + "#🇯🇵 Tokyo"
        val nodes = Parsers.parseSubscriptionPayload("$sip\n$legacy", "sub1", "Sub 1")
        assertEquals(2, nodes.size)
        assertEquals(Protocol.SHADOWSOCKS, nodes[0].protocol)
        assertEquals("US", nodes[0].countryCode)
        assertEquals("JP", nodes[1].countryCode)
    }

    @Test
    fun `parses VMess Base64 payload and round-trips share URI`() {
        val vmessJson = JSONObject()
            .put("v", "2")
            .put("ps", "🇫🇷 Paris WS")
            .put("add", "vm.example.com")
            .put("port", "443")
            .put("id", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
            .put("aid", "0")
            .put("net", "ws")
            .put("host", "cdn.example.com")
            .put("path", "/ws?ed=2048")
            .put("tls", "tls")
            .put("sni", "cdn.example.com")
            .toString()
        val uri = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.toByteArray())
        val nodes = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1")
        assertEquals(1, nodes.size)
        val node = nodes.first()
        assertEquals("FR", node.countryCode)
        val share = Parsers.buildShareUri(node)
        assertTrue(share.startsWith("vmess://"))
        val reparsed = Parsers.parseSubscriptionPayload(share, "sub1", "Sub 1")
        assertEquals(1, reparsed.size)
        assertEquals(node.server, reparsed.first().server)
        assertEquals(node.port, reparsed.first().port)
    }

    @Test
    fun `parses Base64-encoded subscription list`() {
        val raw = "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls#NL One\n" +
            "trojan://pass@b.example.com:443#DE Two"
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray())
        val nodes = Parsers.parseSubscriptionPayload(encoded, "sub1", "Sub 1")
        assertEquals(2, nodes.size)
    }

    @Test
    fun `parses Clash YAML subscription`() {
        val yaml = """
            proxies:
              - name: "🇳🇱 Clash VLESS"
                type: vless
                server: clash.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                servername: clash.example.com
              - name: "🇩🇪 Clash HY2"
                type: hysteria2
                server: hy2.example.com
                port: 8443
                password: secret
        """.trimIndent()
        val nodes = Parsers.parseSubscriptionPayload(yaml, "sub1", "Sub 1")
        assertEquals(2, nodes.size)
        assertEquals(Protocol.VLESS, nodes[0].protocol)
        assertEquals(Protocol.HYSTERIA2, nodes[1].protocol)
    }

    @Test
    fun `same server in different subscriptions gets distinct node IDs`() {
        val uri = "trojan://pass@same.example.com:443#Node"
        val n1 = Parsers.parseSubscriptionPayload(uri, "sub-A", "Sub A").first()
        val n2 = Parsers.parseSubscriptionPayload(uri, "sub-B", "Sub B").first()
        assertNotEquals(n1.id, n2.id)
        val n1Again = Parsers.parseSubscriptionPayload(uri, "sub-A", "Sub A").first()
        assertEquals(n1.id, n1Again.id)
    }

    @Test
    fun `detects info and excluded nodes properly`() {
        val uri = "trojan://pass@127.0.0.1:443#Expire: 10 days"
        val n = Parsers.parseSubscriptionPayload(uri, "sub1", "Sub 1").first()
        assertTrue(Parsers.isExcludedOrInfoNode(n, listOf("expire"), emptyList()))
        assertNotNull(Parsers.detectCountryCode("Frankfurt #1"))
        assertEquals("DE", Parsers.detectCountryCode("Frankfurt #1"))
        assertFalse(
            Parsers.isExcludedOrInfoNode(
                Parsers.parseSubscriptionPayload("trojan://pass@good.example.com:443#NL Fast", "sub1", "Sub 1").first(),
                listOf("expire"),
                listOf("RU")
            )
        )
    }
}
