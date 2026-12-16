package dev.pulsevpn.android.engine

import dev.pulsevpn.android.data.RoutingPresets
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.DnsMode
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.RoutingMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Base64

object SingBoxConfigGen {
    const val PROXY_GROUP_TAG = "PROXY"

    fun generateMainConfig(
        settings: AppSettings,
        poolNodes: List<ProxyNode>,
        activeNodeId: String,
        rulesetsDir: File,
        runtimeDir: File
    ): String {
        val outbounds = JSONArray()
        val validPoolNodes = poolNodes
            .distinctBy { it.id }
            .mapNotNull { node ->
                val sanitized = runCatching { sanitizeAndValidateOutbound(JSONObject(node.singboxOutboundJson)) }.getOrNull()
                if (sanitized != null) node to sanitized else null
            }
        val poolTags = validPoolNodes.map { it.first.id }
        val defaultTag = if (activeNodeId in poolTags) activeNodeId else poolTags.firstOrNull() ?: "direct"
        check(poolTags.isEmpty() || defaultTag in poolTags) {
            "Invariant violated: defaultTag=$defaultTag is not in selector outbounds"
        }

        if (poolTags.isNotEmpty()) {
            outbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", PROXY_GROUP_TAG)
                    .put("outbounds", JSONArray(poolTags))
                    .put("default", defaultTag)
                    .put("interrupt_exist_connections", false)
            )
        } else {
            outbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", PROXY_GROUP_TAG)
                    .put("outbounds", JSONArray(listOf("direct")))
                    .put("default", "direct")
            )
        }

        for ((node, ob) in validPoolNodes) {
            ob.put("tag", node.id)
            outbounds.put(ob)
        }
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))

        // Local .srs rule-sets
        val ruleSetDefs = JSONArray()
        val directRuleSets = mutableListOf<String>()
        if (settings.splitRoutingEnabled && settings.routingMode == RoutingMode.RULE && settings.routing.bypassRu) {
            for (tag in listOf(RuleSetManager.GEOSITE_RU_TAG, RuleSetManager.GEOIP_RU_TAG)) {
                val f = RuleSetManager.fileFor(rulesetsDir, tag)
                if (f.exists() && f.length() > 0) {
                    ruleSetDefs.put(
                        JSONObject()
                            .put("tag", tag)
                            .put("type", "local")
                            .put("format", "binary")
                            .put("path", f.absolutePath)
                    )
                    directRuleSets.add(tag)
                }
            }
        }

        val adblockActive = settings.adblockEnabled &&
            RuleSetManager.fileFor(rulesetsDir, RuleSetManager.ADBLOCK_TAG).let { it.exists() && it.length() > 0 }
        if (adblockActive) {
            ruleSetDefs.put(
                JSONObject()
                    .put("tag", RuleSetManager.ADBLOCK_TAG)
                    .put("type", "local")
                    .put("format", "binary")
                    .put("path", RuleSetManager.fileFor(rulesetsDir, RuleSetManager.ADBLOCK_TAG).absolutePath)
            )
        }

        // Merge user + preset domains & CIDRs
        val directDomains = LinkedHashSet<String>()
        val proxyDomains = LinkedHashSet<String>()
        val directCidrs = LinkedHashSet<String>()
        val proxyCidrs = LinkedHashSet<String>()

        settings.routing.directDomains.map { it.trim() }.filter { it.isNotEmpty() }.forEach { directDomains.add(it) }
        settings.routing.proxyDomains.map { it.trim() }.filter { it.isNotEmpty() }.forEach { proxyDomains.add(it) }

        for (preset in RoutingPresets.all) {
            when (settings.routing.presets[preset.id]) {
                "direct" -> {
                    directDomains.addAll(preset.domains)
                    directCidrs.addAll(preset.ipCidrs)
                }
                "proxy" -> {
                    proxyDomains.addAll(preset.domains)
                    proxyCidrs.addAll(preset.ipCidrs)
                }
            }
        }

        // DNS (sing-box 1.14 typed DNS servers)
        val dnsServers = JSONArray()
            .put(buildDnsServer("dns_direct", settings.directDns, null))
            .put(buildDnsServer("dns_remote", settings.remoteDns, PROXY_GROUP_TAG))

        val useFakeIp = settings.dnsMode == DnsMode.FAKEIP && settings.routingMode != RoutingMode.DIRECT
        if (useFakeIp) {
            dnsServers.put(
                JSONObject()
                    .put("tag", "dns_fakeip")
                    .put("type", "fakeip")
                    .put("inet4_range", "198.18.0.0/15")
            )
        }

        val dnsRules = JSONArray()
        dnsRules.put(
            JSONObject()
                .put("domain_suffix", JSONArray(listOf(".local", ".lan", ".home", ".arpa", ".internal")))
                .put("server", "dns_direct")
        )
        if (settings.blockIpv6Leaks) {
            dnsRules.put(
                JSONObject()
                    .put("query_type", JSONArray(listOf("AAAA")))
                    .put("action", "reject")
            )
        }
        if (adblockActive) {
            dnsRules.put(
                JSONObject()
                    .put("rule_set", JSONArray(listOf(RuleSetManager.ADBLOCK_TAG)))
                    .put("action", "reject")
            )
        }
        if (settings.routingMode != RoutingMode.DIRECT) {
            if (proxyDomains.isNotEmpty()) {
                dnsRules.put(
                    JSONObject()
                        .put("domain_suffix", JSONArray(proxyDomains.toList()))
                        .put("server", if (useFakeIp) "dns_fakeip" else "dns_remote")
                )
            }
            if (directDomains.isNotEmpty()) {
                dnsRules.put(
                    JSONObject()
                        .put("domain_suffix", JSONArray(directDomains.toList()))
                        .put("server", "dns_direct")
                )
            }
        }
        if (settings.routingMode == RoutingMode.RULE && settings.splitRoutingEnabled && settings.routing.bypassRu) {
            dnsRules.put(
                JSONObject()
                    .put("domain_suffix", JSONArray(listOf(".ru", ".rf", ".su", ".xn--p1ai")))
                    .put("server", "dns_direct")
            )
            if (RuleSetManager.GEOSITE_RU_TAG in directRuleSets) {
                dnsRules.put(
                    JSONObject()
                        .put("rule_set", JSONArray(listOf(RuleSetManager.GEOSITE_RU_TAG)))
                        .put("server", "dns_direct")
                )
            }
        }
        if (useFakeIp) {
            dnsRules.put(
                JSONObject()
                    .put("query_type", JSONArray(listOf("A")))
                    .put("server", "dns_fakeip")
            )
        }

        val dnsConfig = JSONObject()
            .put("servers", dnsServers)
            .put("rules", dnsRules)
            .put("final", if (settings.routingMode == RoutingMode.DIRECT) "dns_direct" else "dns_remote")
            .put("strategy", if (settings.blockIpv6Leaks) "ipv4_only" else "prefer_ipv4")

        // Inbounds: fail-closed authenticated mixed (SOCKS5 + HTTP) on 127.0.0.1:mixedPort
        val pwd = settings.localProxyPassword.takeIf { it.length >= 16 }
            ?: error("localProxyPassword не инициализирован — AppSettings должны пройти через PulseDb.loadSettings()")
        val mixedInbound = JSONObject()
            .put("type", "mixed")
            .put("tag", "mixed-in")
            .put("listen", "127.0.0.1")
            .put("listen_port", settings.mixedPort)
            .put(
                "users",
                JSONArray().put(
                    JSONObject()
                        .put("username", "pulse")
                        .put("password", pwd)
                )
            )
        val inbounds = JSONArray().put(mixedInbound)

        // Route rules
        val routeRules = JSONArray()
            .put(JSONObject().put("action", "sniff"))
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(
                JSONObject()
                    .put("ip_cidr", JSONArray(listOf("172.19.0.2/32", "fdfe:dcba:9876::2/128")))
                    .put("port", 53)
                    .put("action", "hijack-dns")
            )
            .put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))

        if (settings.blockIpv6Leaks) {
            routeRules.put(JSONObject().put("ip_cidr", JSONArray(listOf("::/0"))).put("action", "reject"))
        }
        if (adblockActive) {
            routeRules.put(
                JSONObject()
                    .put("rule_set", JSONArray(listOf(RuleSetManager.ADBLOCK_TAG)))
                    .put("action", "reject")
            )
        }
        if (settings.routingMode != RoutingMode.DIRECT) {
            if (proxyDomains.isNotEmpty()) {
                routeRules.put(JSONObject().put("domain_suffix", JSONArray(proxyDomains.toList())).put("outbound", PROXY_GROUP_TAG))
            }
            if (proxyCidrs.isNotEmpty()) {
                routeRules.put(JSONObject().put("ip_cidr", JSONArray(proxyCidrs.toList())).put("outbound", PROXY_GROUP_TAG))
            }
            if (directDomains.isNotEmpty()) {
                routeRules.put(JSONObject().put("domain_suffix", JSONArray(directDomains.toList())).put("outbound", "direct"))
            }
            if (directCidrs.isNotEmpty()) {
                routeRules.put(JSONObject().put("ip_cidr", JSONArray(directCidrs.toList())).put("outbound", "direct"))
            }
        }
        if (settings.routingMode == RoutingMode.RULE && settings.splitRoutingEnabled && settings.routing.bypassRu) {
            routeRules.put(
                JSONObject()
                    .put("domain_suffix", JSONArray(listOf(".ru", ".rf", ".su", ".xn--p1ai")))
                    .put("outbound", "direct")
            )
            if (directRuleSets.isNotEmpty()) {
                routeRules.put(
                    JSONObject()
                        .put("rule_set", JSONArray(directRuleSets))
                        .put("outbound", "direct")
                )
            }
        }

        val routeObj = JSONObject()
            .put("rules", routeRules)
            .put("final", if (settings.routingMode == RoutingMode.DIRECT) "direct" else PROXY_GROUP_TAG)
            .put("default_domain_resolver", "dns_direct")
        if (ruleSetDefs.length() > 0) {
            routeObj.put("rule_set", ruleSetDefs)
        }

        val root = JSONObject()
            .put("log", JSONObject().put("level", "warn").put("timestamp", true))
            .put("dns", dnsConfig)
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("route", routeObj)
            .put(
                "experimental",
                JSONObject()
                    .put(
                        "clash_api",
                        JSONObject()
                            .put("external_controller", "127.0.0.1:${settings.clashApiPort}")
                            .put("secret", settings.clashApiSecret)
                    )
                    .put(
                        "cache_file",
                        JSONObject()
                            .put("enabled", true)
                            .put("path", File(runtimeDir, "cache.db").absolutePath)
                            .put("store_fakeip", useFakeIp)
                    )
            )

        return root.toString(2)
    }

    fun generateScannerConfig(nodes: List<ProxyNode>, clashPort: Int, secret: String): String {
        val outbounds = JSONArray()
        val seen = HashSet<String>()
        for (node in nodes) {
            if (!seen.add(node.id)) continue
            runCatching {
                val ob = sanitizeAndValidateOutbound(JSONObject(node.singboxOutboundJson))
                if (ob != null) {
                    ob.put("tag", node.id)
                    outbounds.put(ob)
                }
            }
        }
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))

        return JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put(
                "dns",
                JSONObject()
                    .put(
                        "servers",
                        JSONArray().put(
                            JSONObject().put("tag", "dns_local").put("type", "udp").put("server", "77.88.8.8")
                        )
                    )
                    .put("final", "dns_local")
                    .put("strategy", "ipv4_only")
            )
            .put("inbounds", JSONArray())
            .put("outbounds", outbounds)
            .put(
                "route",
                JSONObject()
                    .put("final", "direct")
                    .put("default_domain_resolver", "dns_local")
            )
            .put(
                "experimental",
                JSONObject().put(
                    "clash_api",
                    JSONObject()
                        .put("external_controller", "127.0.0.1:$clashPort")
                        .put("secret", secret)
                )
            )
            .toString()
    }

    fun generateHevTunnelConfig(
        socksPort: Int,
        username: String = "pulse",
        password: String = ""
    ): String {
        val authBlock = if (password.isNotBlank()) {
            val safeUser = username.replace("'", "''")
            val safePass = password.replace("'", "''")
            "\n          username: '$safeUser'\n          password: '$safePass'"
        } else {
            ""
        }
        return """
        tunnel:
          mtu: 8500
          ipv4: 172.19.0.1
          ipv6: 'fdfe:dcba:9876::1'
        socks5:
          port: $socksPort
          address: 127.0.0.1
          udp: 'udp'$authBlock
        misc:
          task-stack-size: 81920
          connect-timeout: 5000
          read-write-timeout: 60000
          log-level: warn
        """.trimIndent()
    }

    private fun buildDnsServer(tag: String, spec: String, detour: String?): JSONObject {
        val trimmed = spec.trim()
        val obj = JSONObject().put("tag", tag)
        if (trimmed.isEmpty() || trimmed.equals("local", ignoreCase = true)) {
            return obj.put("type", "udp").put("server", "77.88.8.8")
        }
        if (trimmed.contains("://")) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            val host = uri?.host ?: "1.1.1.1"
            val isIp = runCatching {
                host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) || host.contains(':')
            }.getOrDefault(false)
            when (uri?.scheme?.lowercase()) {
                "https" -> {
                    obj.put("type", "https").put("server", host)
                    if ((uri.port) > 0) obj.put("server_port", uri.port)
                    if (!uri.path.isNullOrEmpty() && uri.path != "/") obj.put("path", uri.path)
                }
                "tls" -> {
                    obj.put("type", "tls").put("server", host)
                    if (uri.port > 0) obj.put("server_port", uri.port)
                }
                "tcp" -> {
                    obj.put("type", "tcp").put("server", host)
                    if (uri.port > 0) obj.put("server_port", uri.port)
                }
                else -> {
                    obj.put("type", "udp").put("server", host)
                    if ((uri?.port ?: -1) > 0) obj.put("server_port", uri!!.port)
                }
            }
            if (!isIp && tag != "dns_direct") {
                obj.put("domain_resolver", "dns_direct")
            }
        } else {
            obj.put("type", "udp").put("server", trimmed)
        }
        if (detour != null) obj.put("detour", detour)
        return obj
    }

    /**
     * Normalizes a single port or port-range token into sing-box's strict "start:end" format
     * (1..65535, start <= end). Returns null for malformed tokens.
     */
    fun normalizePortRange(raw: String): String? {
        val cleaned = raw.trim().replace('-', ':')
        if (cleaned.isEmpty()) return null
        if (!cleaned.contains(':')) {
            val p = cleaned.toIntOrNull() ?: return null
            return if (p in 1..65535) "$p:$p" else null
        }
        val parts = cleaned.split(':')
        if (parts.size != 2) return null
        val a = parts[0].trim().toIntOrNull() ?: return null
        val b = parts[1].trim().toIntOrNull() ?: return null
        if (a !in 1..65535 || b !in 1..65535) return null
        return "${minOf(a, b)}:${maxOf(a, b)}"
    }

    /**
     * Self-healing helper: if sing-box fails with `initialize outbound[N]: ...`,
     * removes that single broken outbound from config.json and selector.outbounds
     * so the remaining candidates still connect seamlessly.
     */
    fun removeOutboundAtIndex(configJson: String, badIndex: Int): Pair<String, String>? {
        val root = runCatching { JSONObject(configJson) }.getOrNull() ?: return null
        val outbounds = root.optJSONArray("outbounds") ?: return null
        if (badIndex !in 1 until outbounds.length()) return null
        val badObj = outbounds.optJSONObject(badIndex) ?: return null
        val badType = badObj.optString("type").lowercase()
        if (badType == "selector" || badType == "direct") return null
        val badTag = badObj.optString("tag").ifEmpty { return null }

        val newOutbounds = JSONArray()
        for (i in 0 until outbounds.length()) {
            if (i != badIndex) newOutbounds.put(outbounds.get(i))
        }
        val selector = newOutbounds.optJSONObject(0) ?: return null
        val selList = selector.optJSONArray("outbounds") ?: return null
        val newSelList = JSONArray()
        for (i in 0 until selList.length()) {
            val t = selList.optString(i)
            if (t.isNotEmpty() && t != badTag) newSelList.put(t)
        }
        if (newSelList.length() == 0) return null
        selector.put("outbounds", newSelList)
        if (selector.optString("default") == badTag) {
            selector.put("default", newSelList.getString(0))
        }
        root.put("outbounds", newOutbounds)
        return root.toString(2) to badTag
    }

    /**
     * Defensive runtime sanitizer & validator for persisted SQLite outbound JSONs:
     * strips invalid/null VLESS flow, normalizes Hysteria2 server_ports ("start:end"),
     * removes bogus "null" strings, and REJECTS (returns null) malformed nodes
     * so one broken node in a 1500-node subscription can NEVER crash sing-box!
     */
    fun sanitizeAndValidateOutbound(ob: JSONObject): JSONObject? {
        val type = ob.optString("type", "").lowercase()
        val server = ob.optString("server", "").trim()
        if (server.isEmpty() ||
            server.equals("null", ignoreCase = true) ||
            server.equals("localhost", ignoreCase = true) ||
            server.startsWith("127.") ||
            server == "0.0.0.0" ||
            server == "::" ||
            server == "::1"
        ) return null

        val port = ob.optInt("server_port", 0)
        if (type == "hysteria2" && ob.has("server_ports")) {
            val rawArr = ob.optJSONArray("server_ports")
            val validRanges = mutableListOf<String>()
            if (rawArr != null) {
                for (i in 0 until rawArr.length()) {
                    val norm = normalizePortRange(rawArr.optString(i, ""))
                    if (norm != null) validRanges.add(norm)
                }
            }
            when {
                validRanges.isEmpty() -> {
                    ob.remove("server_ports")
                    if (port !in 1..65535) return null
                }
                validRanges.size == 1 && validRanges[0].substringBefore(':') == validRanges[0].substringAfter(':') -> {
                    val singlePort = validRanges[0].substringBefore(':').toInt()
                    ob.remove("server_ports")
                    ob.put("server_port", singlePort)
                }
                else -> {
                    ob.remove("server_port")
                    ob.put("server_ports", JSONArray(validRanges))
                }
            }
        } else {
            ob.remove("server_ports")
            if (port !in 1..65535) return null
        }

        when (type) {
            "vless", "vmess" -> {
                val uuid = if (ob.isNull("uuid")) "" else ob.optString("uuid", "").trim()
                if (uuid.length < 8 || uuid.equals("null", true)) return null
                if (ob.has("packet_encoding")) {
                    val pe = if (ob.isNull("packet_encoding")) "" else ob.optString("packet_encoding", "").trim().lowercase()
                    if (pe == "xudp" || pe == "packetaddr") {
                        ob.put("packet_encoding", pe)
                    } else {
                        ob.remove("packet_encoding")
                    }
                }
            }
            "hysteria2", "trojan" -> {
                val pw = if (ob.isNull("password")) "" else ob.optString("password", "").trim()
                if (pw.isEmpty() || pw.equals("null", true)) return null
                if (type == "hysteria2" && ob.has("obfs")) {
                    val obfsObj = ob.optJSONObject("obfs")
                    val obfsType = obfsObj?.optString("type", "")?.trim()?.lowercase().orEmpty()
                    val obfsPw = obfsObj?.optString("password", "")?.trim().orEmpty()
                    if (obfsType != "salamander" || obfsPw.isEmpty() || obfsPw.equals("null", true)) {
                        ob.remove("obfs")
                    }
                }
            }
            "shadowsocks" -> {
                val method = if (ob.isNull("method")) "" else ob.optString("method", "").trim()
                val pw = if (ob.isNull("password")) "" else ob.optString("password", "")
                if (method.isEmpty() || pw.isEmpty()) return null
            }
            "tuic" -> {
                val uuid = if (ob.isNull("uuid")) "" else ob.optString("uuid", "").trim()
                if (uuid.length < 8) return null
                val cc = ob.optString("congestion_control", "bbr").trim().lowercase()
                if (cc !in setOf("cubic", "new_reno", "bbr")) {
                    ob.put("congestion_control", "bbr")
                }
            }
            else -> return null
        }

        if (ob.has("transport")) {
            val trObj = ob.optJSONObject("transport")
            if (trObj == null) {
                ob.remove("transport")
            } else {
                val trType = trObj.optString("type", "").trim().lowercase()
                when (trType) {
                    "", "tcp", "none", "raw" -> ob.remove("transport")
                    "ws", "grpc", "http", "httpupgrade", "quic" -> {}
                    else -> return null
                }
            }
        }

        if (type == "vless" && ob.has("flow")) {
            val flow = if (ob.isNull("flow")) "" else ob.optString("flow", "").trim().removeSuffix("-udp443")
            if (flow.equals("xtls-rprx-vision", ignoreCase = true)) {
                ob.put("flow", "xtls-rprx-vision")
            } else {
                ob.remove("flow")
            }
        }

        ob.optJSONObject("tls")?.let { tls ->
            if (tls.has("server_name") && (tls.isNull("server_name") || tls.optString("server_name").equals("null", true) || tls.optString("server_name").isBlank())) {
                tls.put("server_name", server)
            }
            var realityEnabled = false
            tls.optJSONObject("reality")?.let { r ->
                if (r.optBoolean("enabled", false)) {
                    val pbk = if (r.isNull("public_key")) "" else r.optString("public_key", "").trim()
                    if (!isValidRealityPublicKey(pbk)) return null
                    r.put("public_key", pbk)
                    if (r.has("short_id")) {
                        val sid = if (r.isNull("short_id")) "" else r.optString("short_id", "").trim()
                        val validSid = sid.isNotEmpty() &&
                            !sid.equals("null", true) &&
                            sid.length <= 16 &&
                            sid.length % 2 == 0 &&
                            sid.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                        if (validSid) r.put("short_id", sid) else r.remove("short_id")
                    }
                    realityEnabled = true
                }
            }
            tls.optJSONObject("utls")?.let { u ->
                val validFps = setOf("chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized")
                val fp = if (u.isNull("fingerprint")) "" else u.optString("fingerprint", "").trim().lowercase()
                if (fp in validFps) {
                    u.put("fingerprint", fp)
                } else if (realityEnabled || u.optBoolean("enabled", false)) {
                    u.put("fingerprint", "chrome")
                } else {
                    tls.remove("utls")
                }
            }
        }
        return ob
    }

    private fun isValidRealityPublicKey(pbk: String): Boolean {
        if (pbk.isEmpty() || pbk.equals("null", true)) return false
        val padded = when (pbk.length % 4) {
            2 -> "$pbk=="
            3 -> "$pbk="
            else -> pbk
        }
        val bytes = runCatching { Base64.getUrlDecoder().decode(padded) }
            .recoverCatching { Base64.getDecoder().decode(padded) }
            .getOrNull() ?: return false
        return bytes.size == 32
    }
}
