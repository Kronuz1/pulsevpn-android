package dev.pulsevpn.android.data

import android.util.Base64
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.Yaml
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

object Parsers {

    fun computeNodeId(
        protocol: Protocol,
        server: String,
        port: Int,
        cred: String,
        sni: String,
        extra: String
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val raw = "${protocol.wire}|${server.lowercase()}|$port|$cred|${sni.lowercase()}|$extra"
        val hex = md.digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "n_${hex.take(16)}"
    }

    fun decodeBase64Flexible(input: String): ByteArray? {
        val cleaned = input.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return null
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return runCatching { Base64.decode(padded, Base64.DEFAULT) }
            .recoverCatching { Base64.decode(padded, Base64.URL_SAFE) }
            .getOrNull()
    }

    fun decodeTitleValue(raw: String): String? {
        val trimmed = raw.trim().trim('"', '\'').trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > 7 && trimmed.substring(0, 7).equals("base64:", ignoreCase = true)) {
            val decoded = decodeBase64Flexible(trimmed.substring(7).trim())
                ?.toString(Charsets.UTF_8)?.trim()
            if (!decoded.isNullOrEmpty()) return decoded
        }
        if (trimmed.contains('%')) {
            val dec = runCatching { URLDecoder.decode(trimmed, "UTF-8").trim() }.getOrNull()
            if (!dec.isNullOrEmpty()) return dec
        }
        return trimmed
    }

    fun scanCommentLinesForTitle(text: String): String? {
        val prefixes = listOf("profile-title:", "name-title:", "profile-name:", "title:")
        for (line in text.lineSequence().take(20)) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("#")) continue
            val rest = trimmed.removePrefix("#").trim()
            for (p in prefixes) {
                if (rest.length > p.length && rest.substring(0, p.length).equals(p, ignoreCase = true)) {
                    decodeTitleValue(rest.substring(p.length))?.let { return it }
                }
            }
        }
        return null
    }

    fun extractTitleFromBody(body: String): String? {
        scanCommentLinesForTitle(body)?.let { return it }
        val decoded = decodeBase64Flexible(body.trim())?.toString(Charsets.UTF_8)
        if (decoded != null) {
            scanCommentLinesForTitle(decoded)?.let { return it }
        }
        return null
    }

    fun parseSubscriptionPayload(raw: String, subId: String, subName: String): List<ProxyNode> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseSingboxJson(trimmed, subId, subName)?.let { return dedup(it) }
            parseXrayJson(trimmed, subId, subName)?.let { return dedup(it) }
        }

        parseClashYaml(trimmed, subId, subName)?.let { return dedup(it) }

        var nodes = parseUriLines(trimmed, subId, subName)
        if (nodes.isEmpty()) {
            val decoded = decodeBase64Flexible(trimmed)?.toString(Charsets.UTF_8)
            if (!decoded.isNullOrBlank()) {
                val dTrim = decoded.trimStart()
                if (dTrim.startsWith("{") || dTrim.startsWith("[")) {
                    parseSingboxJson(dTrim, subId, subName)?.let { return dedup(it) }
                    parseXrayJson(dTrim, subId, subName)?.let { return dedup(it) }
                }
                parseClashYaml(decoded, subId, subName)?.let { return dedup(it) }
                nodes = parseUriLines(decoded, subId, subName)
            }
        }
        return dedup(nodes)
    }

    private fun dedup(nodes: List<ProxyNode>): List<ProxyNode> {
        val seen = HashSet<String>()
        return nodes.filter { seen.add(it.id) }
    }

    private fun parseUriLines(text: String, subId: String, subName: String): List<ProxyNode> {
        val out = mutableListOf<ProxyNode>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val node = runCatching {
                when {
                    line.startsWith("vless://") -> parseVless(line, subId, subName)
                    line.startsWith("hysteria2://") || line.startsWith("hy2://") -> parseHysteria2(line, subId, subName)
                    line.startsWith("vmess://") -> parseVmess(line, subId, subName)
                    line.startsWith("trojan://") -> parseTrojan(line, subId, subName)
                    else -> null
                }
            }.getOrNull()
            if (node != null) out.add(node)
        }
        return out
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx)).lowercase()
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun decodeFragment(frag: String?, fallback: String): String {
        if (frag.isNullOrBlank()) return fallback
        return runCatching { URLDecoder.decode(frag, "UTF-8").trim() }.getOrDefault(frag.trim())
            .ifEmpty { fallback }
    }

    private fun buildTransport(
        network: String,
        host: String?,
        path: String?,
        serviceName: String?,
        outbound: JSONObject
    ): String {
        return when (network.lowercase()) {
            "ws" -> {
                val tr = JSONObject().put("type", "ws")
                val rawPath = path ?: "/"
                val qIdx = rawPath.indexOf('?')
                var cleanPath = rawPath
                if (qIdx >= 0) {
                    val base = rawPath.substring(0, qIdx).ifEmpty { "/" }
                    val q = rawPath.substring(qIdx + 1)
                    for (p in q.split('&')) {
                        if (p.startsWith("ed=")) {
                            p.removePrefix("ed=").toIntOrNull()?.let { ed ->
                                cleanPath = base
                                tr.put("max_early_data", ed)
                                tr.put("early_data_header_name", "Sec-WebSocket-Protocol")
                            }
                        }
                    }
                }
                tr.put("path", cleanPath)
                if (!host.isNullOrEmpty()) {
                    tr.put("headers", JSONObject().put("Host", host))
                }
                outbound.put("transport", tr)
                "ws:${host.orEmpty()}:$cleanPath"
            }
            "grpc" -> {
                val svc = (serviceName ?: path ?: "").trimStart('/')
                outbound.put("transport", JSONObject().put("type", "grpc").put("service_name", svc))
                "grpc:$svc"
            }
            "httpupgrade" -> {
                val tr = JSONObject().put("type", "httpupgrade").put("path", path ?: "/")
                if (!host.isNullOrEmpty()) tr.put("host", host)
                outbound.put("transport", tr)
                "httpupgrade:${host.orEmpty()}:${path ?: "/"}"
            }
            "http", "h2" -> {
                val tr = JSONObject().put("type", "http").put("path", path ?: "/")
                if (!host.isNullOrEmpty()) {
                    tr.put("host", JSONArray(host.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
                }
                outbound.put("transport", tr)
                "http:${host.orEmpty()}:${path ?: "/"}"
            }
            else -> "tcp"
        }
    }

    private fun parseVless(uriStr: String, subId: String, subName: String): ProxyNode? {
        val uri = URI(uriStr)
        val uuid = uri.userInfo?.takeIf { it.isNotEmpty() } ?: return null
        val server = uri.host?.trim('[', ']') ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val name = decodeFragment(uri.rawFragment, "$server:$port")
        val params = parseQuery(uri.rawQuery)

        val security = params["security"]?.lowercase() ?: "none"
        val network = params["type"]?.lowercase() ?: "tcp"
        if (network in setOf("xhttp", "splithttp", "kcp", "mkcp")) return null

        val ob = JSONObject()
            .put("type", "vless")
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("packet_encoding", params["packetencoding"]?.ifEmpty { null } ?: "xudp")

        params["flow"]?.trimEnd()?.removeSuffix("-udp443")?.takeIf { it.isNotEmpty() }?.let {
            ob.put("flow", it)
        }

        val sni = params["sni"]?.ifEmpty { null }
            ?: params["servername"]?.ifEmpty { null }
            ?: params["host"]?.ifEmpty { null }

        if (security == "tls" || security == "reality") {
            val tls = JSONObject()
                .put("enabled", true)
                .put("server_name", sni ?: server)
            val insecure = params["allowinsecure"] ?: params["insecure"]
            if (insecure == "1" || insecure.equals("true", ignoreCase = true)) {
                tls.put("insecure", true)
            }
            params["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let {
                tls.put("alpn", JSONArray(it))
            }
            val fp = params["fp"]?.ifEmpty { null } ?: params["fingerprint"]?.ifEmpty { null }
            if (security == "reality") {
                val reality = JSONObject().put("enabled", true)
                params["pbk"]?.takeIf { it.isNotEmpty() }?.let { reality.put("public_key", it) }
                params["sid"]?.takeIf { it.isNotEmpty() }?.let { reality.put("short_id", it) }
                tls.put("reality", reality)
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp ?: "chrome"))
            } else if (fp != null) {
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
            }
            ob.put("tls", tls)
        }

        val trKey = buildTransport(network, params["host"], params["path"], params["servicename"], ob)
        val id = computeNodeId(Protocol.VLESS, server, port, uuid, sni.orEmpty(), "$security:$network:$trKey")
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.VLESS,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun parseHysteria2(uriStr: String, subId: String, subName: String): ProxyNode? {
        val norm = if (uriStr.startsWith("hy2://")) "hysteria2://${uriStr.removePrefix("hy2://")}" else uriStr
        val uri = URI(norm)
        val password = uri.userInfo?.takeIf { it.isNotEmpty() } ?: return null
        val server = uri.host?.trim('[', ']') ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val name = decodeFragment(uri.rawFragment, "$server:$port")
        val params = parseQuery(uri.rawQuery)

        val ob = JSONObject()
            .put("type", "hysteria2")
            .put("server", server)
            .put("password", password)

        val mport = params["mport"]?.ifEmpty { null } ?: params["ports"]?.ifEmpty { null }
        if (mport != null) {
            val list = mport.split(',').map { it.trim().replace('-', ':') }.filter { it.isNotEmpty() }
            if (list.isNotEmpty()) ob.put("server_ports", JSONArray(list)) else ob.put("server_port", port)
        } else {
            ob.put("server_port", port)
        }

        params["upmbps"]?.toIntOrNull()?.let { ob.put("up_mbps", it) }
        params["downmbps"]?.toIntOrNull()?.let { ob.put("down_mbps", it) }

        val obfs = params["obfs"]?.takeIf { it.isNotEmpty() && it != "none" }
        if (obfs != null) {
            val o = JSONObject().put("type", obfs)
            params["obfs-password"]?.takeIf { it.isNotEmpty() }?.let { o.put("password", it) }
            ob.put("obfs", o)
        }

        val sni = params["sni"]?.ifEmpty { null } ?: params["peer"]?.ifEmpty { null }
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", sni ?: server)
        val insecure = params["insecure"] ?: params["allowinsecure"]
        if (insecure == "1" || insecure.equals("true", ignoreCase = true)) {
            tls.put("insecure", true)
        }
        params["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }?.let {
            tls.put("alpn", JSONArray(it))
        }
        ob.put("tls", tls)

        val id = computeNodeId(Protocol.HYSTERIA2, server, port, password, sni.orEmpty(), obfs.orEmpty())
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.HYSTERIA2,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun parseVmess(uriStr: String, subId: String, subName: String): ProxyNode? {
        val raw = decodeBase64Flexible(uriStr.removePrefix("vmess://").trim())?.toString(Charsets.UTF_8) ?: return null
        val obj = JSONObject(raw)
        val server = obj.optString("add").takeIf { it.isNotEmpty() } ?: return null
        val port = obj.optString("port").toIntOrNull() ?: obj.optInt("port", 443)
        val uuid = obj.optString("id").takeIf { it.isNotEmpty() } ?: return null
        val aid = obj.optString("aid").toIntOrNull() ?: obj.optInt("aid", 0)
        val scy = obj.optString("scy").ifEmpty { "auto" }
        val network = obj.optString("net").lowercase().ifEmpty { "tcp" }
        val name = obj.optString("ps").trim().ifEmpty { "$server:$port" }
        val host = obj.optString("host").ifEmpty { null }
        val path = obj.optString("path").ifEmpty { null }
        val tlsStr = obj.optString("tls").lowercase()
        val sni = obj.optString("sni").ifEmpty { null } ?: host

        val ob = JSONObject()
            .put("type", "vmess")
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("security", scy)
            .put("alter_id", aid)

        if (tlsStr == "tls") {
            val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
            obj.optString("fp").takeIf { it.isNotEmpty() }?.let {
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
            }
            if (obj.optBoolean("skip-cert-verify", false)) tls.put("insecure", true)
            ob.put("tls", tls)
        }

        val trKey = buildTransport(network, host, path, path, ob)
        val id = computeNodeId(Protocol.VMESS, server, port, uuid, sni.orEmpty(), "$tlsStr:$network:$trKey")
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.VMESS,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun parseTrojan(uriStr: String, subId: String, subName: String): ProxyNode? {
        val uri = URI(uriStr)
        val password = uri.userInfo?.takeIf { it.isNotEmpty() } ?: return null
        val server = uri.host?.trim('[', ']') ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val name = decodeFragment(uri.rawFragment, "$server:$port")
        val params = parseQuery(uri.rawQuery)

        val network = params["type"]?.lowercase() ?: "tcp"
        val sni = params["sni"]?.ifEmpty { null } ?: params["peer"]?.ifEmpty { null } ?: params["host"]?.ifEmpty { null }

        val ob = JSONObject()
            .put("type", "trojan")
            .put("server", server)
            .put("server_port", port)
            .put("password", password)

        if (params["security"]?.lowercase() != "none") {
            val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
            val insecure = params["allowinsecure"] ?: params["insecure"]
            if (insecure == "1" || insecure.equals("true", ignoreCase = true)) tls.put("insecure", true)
            (params["fp"] ?: params["fingerprint"])?.takeIf { it.isNotEmpty() }?.let {
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
            }
            ob.put("tls", tls)
        }

        val trKey = buildTransport(network, params["host"], params["path"], params["servicename"], ob)
        val id = computeNodeId(Protocol.TROJAN, server, port, password, sni.orEmpty(), "$network:$trKey")
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.TROJAN,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun parseSingboxJson(text: String, subId: String, subName: String): List<ProxyNode>? {
        val configs = runCatching {
            if (text.trimStart().startsWith("[")) {
                val arr = JSONArray(text)
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            } else {
                listOf(JSONObject(text))
            }
        }.getOrNull() ?: return null

        val out = mutableListOf<ProxyNode>()
        for (cfg in configs) {
            val obs = cfg.optJSONArray("outbounds") ?: continue
            val remarks = cfg.optString("remarks").trim().ifEmpty { null }
            for (i in 0 until obs.length()) {
                val obj = obs.optJSONObject(i) ?: continue
                val type = obj.optString("type")
                val proto = when (type) {
                    "vless" -> Protocol.VLESS
                    "hysteria2" -> Protocol.HYSTERIA2
                    "vmess" -> Protocol.VMESS
                    "trojan" -> Protocol.TROJAN
                    else -> continue
                }
                val server = obj.optString("server").takeIf { it.isNotEmpty() } ?: continue
                val port = obj.optInt("server_port", 443)
                val tag = obj.optString("tag").ifEmpty { server }
                val name = when {
                    remarks != null && tag.isNotEmpty() && tag != remarks -> "$remarks ($tag)"
                    remarks != null -> remarks
                    else -> tag
                }
                val cred = obj.optString("uuid").ifEmpty { obj.optString("password") }
                val sni = obj.optJSONObject("tls")?.optString("server_name").orEmpty()
                val tr = obj.optJSONObject("transport")?.optString("type") ?: "tcp"
                val clean = JSONObject(obj.toString())
                clean.remove("tag")
                clean.remove("detour")
                out.add(
                    ProxyNode(
                        id = computeNodeId(proto, server, port, cred, sni, tr),
                        subscriptionId = subId,
                        subscriptionName = subName,
                        name = name,
                        protocol = proto,
                        server = server,
                        port = port,
                        countryCode = detectCountryCode(name),
                        singboxOutboundJson = clean.toString()
                    )
                )
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun parseXrayJson(text: String, subId: String, subName: String): List<ProxyNode>? {
        val profiles = runCatching {
            if (text.trimStart().startsWith("[")) {
                val arr = JSONArray(text)
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            } else {
                listOf(JSONObject(text))
            }
        }.getOrNull() ?: return null

        val out = mutableListOf<ProxyNode>()
        for (profile in profiles) {
            val obs = profile.optJSONArray("outbounds") ?: continue
            val remarks = profile.optString("remarks").trim().ifEmpty { null }
            val proxyObs = (0 until obs.length()).mapNotNull { obs.optJSONObject(it) }
                .filter { it.optString("protocol").lowercase() in setOf("vless", "vmess", "trojan") }
            val multi = proxyObs.size > 1

            proxyObs.forEachIndexed { idx, obj ->
                val tag = obj.optString("tag").trim().ifEmpty { null }
                val name = when {
                    remarks != null && tag != null && multi -> "$remarks ($tag)"
                    remarks != null && multi -> "$remarks (#${idx + 1})"
                    remarks != null -> remarks
                    tag != null -> tag
                    else -> "Xray #${idx + 1}"
                }
                xrayOutboundToNode(obj, name, subId, subName)?.let { out.add(it) }
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun xrayOutboundToNode(obj: JSONObject, name: String, subId: String, subName: String): ProxyNode? {
        val protoStr = obj.optString("protocol").lowercase()
        val settings = obj.optJSONObject("settings") ?: return null
        val stream = obj.optJSONObject("streamSettings")

        val proto: Protocol
        val server: String
        val port: Int
        val cred: String
        val ob = JSONObject()

        when (protoStr) {
            "vless" -> {
                val vnext = settings.optJSONArray("vnext")?.optJSONObject(0) ?: return null
                server = vnext.optString("address").takeIf { it.isNotEmpty() } ?: return null
                port = vnext.optInt("port", 443)
                val user = vnext.optJSONArray("users")?.optJSONObject(0) ?: return null
                cred = user.optString("id").takeIf { it.isNotEmpty() } ?: return null
                proto = Protocol.VLESS
                ob.put("type", "vless").put("server", server).put("server_port", port)
                    .put("uuid", cred).put("packet_encoding", "xudp")
                user.optString("flow").removeSuffix("-udp443").takeIf { it.isNotEmpty() }?.let { ob.put("flow", it) }
            }
            "vmess" -> {
                val vnext = settings.optJSONArray("vnext")?.optJSONObject(0) ?: return null
                server = vnext.optString("address").takeIf { it.isNotEmpty() } ?: return null
                port = vnext.optInt("port", 443)
                val user = vnext.optJSONArray("users")?.optJSONObject(0) ?: return null
                cred = user.optString("id").takeIf { it.isNotEmpty() } ?: return null
                proto = Protocol.VMESS
                ob.put("type", "vmess").put("server", server).put("server_port", port)
                    .put("uuid", cred)
                    .put("alter_id", user.optInt("alterId", 0))
                    .put("security", user.optString("security").ifEmpty { "auto" })
            }
            "trojan" -> {
                val srv = settings.optJSONArray("servers")?.optJSONObject(0) ?: return null
                server = srv.optString("address").takeIf { it.isNotEmpty() } ?: return null
                port = srv.optInt("port", 443)
                cred = srv.optString("password").takeIf { it.isNotEmpty() } ?: return null
                proto = Protocol.TROJAN
                ob.put("type", "trojan").put("server", server).put("server_port", port).put("password", cred)
            }
            else -> return null
        }

        var sniKey = ""
        var netKey = "tcp"
        if (stream != null) {
            val network = stream.optString("network").lowercase().ifEmpty { "tcp" }
            if (network in setOf("xhttp", "splithttp", "kcp", "mkcp", "quic")) return null
            netKey = when (network) {
                "ws" -> {
                    val ws = stream.optJSONObject("wsSettings")
                    val path = ws?.optString("path")?.ifEmpty { null }
                    val host = ws?.optString("host")?.ifEmpty { null }
                        ?: ws?.optJSONObject("headers")?.optString("Host")?.ifEmpty { null }
                        ?: ws?.optJSONObject("headers")?.optString("host")?.ifEmpty { null }
                    buildTransport("ws", host, path, null, ob)
                }
                "grpc" -> {
                    val svc = stream.optJSONObject("grpcSettings")?.optString("serviceName")?.ifEmpty { null }
                    buildTransport("grpc", null, null, svc, ob)
                }
                "httpupgrade" -> {
                    val hu = stream.optJSONObject("httpupgradeSettings")
                    buildTransport("httpupgrade", hu?.optString("host")?.ifEmpty { null }, hu?.optString("path")?.ifEmpty { null }, null, ob)
                }
                "http", "h2" -> {
                    val hs = stream.optJSONObject("httpSettings")
                    val host = hs?.optJSONArray("host")?.optString(0)?.ifEmpty { null }
                    buildTransport("http", host, hs?.optString("path")?.ifEmpty { null }, null, ob)
                }
                else -> "tcp"
            }

            when (stream.optString("security").lowercase()) {
                "reality" -> {
                    val rs = stream.optJSONObject("realitySettings") ?: return null
                    val pbk = rs.optString("publicKey").takeIf { it.isNotEmpty() } ?: return null
                    val sni = rs.optString("serverName").ifEmpty { server }
                    sniKey = sni
                    val fp = rs.optString("fingerprint").ifEmpty { "chrome" }
                    val reality = JSONObject().put("enabled", true).put("public_key", pbk)
                    rs.optString("shortId").takeIf { it.isNotEmpty() }?.let { reality.put("short_id", it) }
                    ob.put(
                        "tls",
                        JSONObject().put("enabled", true).put("server_name", sni)
                            .put("reality", reality)
                            .put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
                    )
                }
                "tls" -> {
                    val ts = stream.optJSONObject("tlsSettings")
                    val sni = ts?.optString("serverName")?.ifEmpty { null } ?: server
                    sniKey = sni
                    val tls = JSONObject().put("enabled", true).put("server_name", sni)
                    if (ts?.optBoolean("allowInsecure", false) == true) tls.put("insecure", true)
                    ts?.optJSONArray("alpn")?.takeIf { it.length() > 0 }?.let { tls.put("alpn", it) }
                    ts?.optString("fingerprint")?.takeIf { it.isNotEmpty() }?.let {
                        tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
                    }
                    ob.put("tls", tls)
                }
            }
        }

        return ProxyNode(
            id = computeNodeId(proto, server, port, cred, sniKey, netKey),
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = proto,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseClashYaml(text: String, subId: String, subName: String): List<ProxyNode>? {
        if (!text.contains("proxies:")) return null
        val root = runCatching { Yaml().load<Map<String, Any?>>(text) }.getOrNull() ?: return null
        val proxies = root["proxies"] as? List<Map<String, Any?>> ?: return null
        val out = mutableListOf<ProxyNode>()

        for (p in proxies) {
            val type = p["type"]?.toString()?.lowercase() ?: continue
            val server = p["server"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
            val port = p["port"]?.toString()?.toIntOrNull() ?: 443
            val name = p["name"]?.toString()?.ifEmpty { null } ?: "$server:$port"
            val ob = JSONObject()

            val node = when (type) {
                "vless" -> {
                    val uuid = p["uuid"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    ob.put("type", "vless").put("server", server).put("server_port", port)
                        .put("uuid", uuid).put("packet_encoding", "xudp")
                    p["flow"]?.toString()?.removeSuffix("-udp443")?.takeIf { it.isNotEmpty() }?.let { ob.put("flow", it) }
                    val sni = (p["servername"] ?: p["sni"])?.toString()?.ifEmpty { null }
                    val realityOpts = p["reality-opts"] as? Map<String, Any?>
                    if (p["tls"] == true || realityOpts != null) {
                        val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                        if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                        val fp = p["client-fingerprint"]?.toString()?.ifEmpty { null }
                        if (realityOpts != null) {
                            val r = JSONObject().put("enabled", true)
                            realityOpts["public-key"]?.toString()?.let { r.put("public_key", it) }
                            realityOpts["short-id"]?.toString()?.let { r.put("short_id", it) }
                            tls.put("reality", r)
                            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp ?: "chrome"))
                        } else if (fp != null) {
                            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
                        }
                        ob.put("tls", tls)
                    }
                    val tr = clashTransport(p, ob)
                    ProxyNode(computeNodeId(Protocol.VLESS, server, port, uuid, sni.orEmpty(), tr), subId, subName, name, Protocol.VLESS, server, port, detectCountryCode(name), ob.toString())
                }
                "hysteria2" -> {
                    val pw = p["password"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val sni = p["sni"]?.toString()?.ifEmpty { null }
                    ob.put("type", "hysteria2").put("server", server).put("server_port", port).put("password", pw)
                    val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                    if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                    ob.put("tls", tls)
                    ProxyNode(computeNodeId(Protocol.HYSTERIA2, server, port, pw, sni.orEmpty(), ""), subId, subName, name, Protocol.HYSTERIA2, server, port, detectCountryCode(name), ob.toString())
                }
                "vmess" -> {
                    val uuid = p["uuid"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val sni = (p["servername"] ?: p["sni"])?.toString()?.ifEmpty { null }
                    ob.put("type", "vmess").put("server", server).put("server_port", port)
                        .put("uuid", uuid).put("security", p["cipher"]?.toString() ?: "auto")
                        .put("alter_id", p["alterId"]?.toString()?.toIntOrNull() ?: 0)
                    if (p["tls"] == true) {
                        val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                        if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                        ob.put("tls", tls)
                    }
                    val tr = clashTransport(p, ob)
                    ProxyNode(computeNodeId(Protocol.VMESS, server, port, uuid, sni.orEmpty(), tr), subId, subName, name, Protocol.VMESS, server, port, detectCountryCode(name), ob.toString())
                }
                "trojan" -> {
                    val pw = p["password"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val sni = p["sni"]?.toString()?.ifEmpty { null }
                    ob.put("type", "trojan").put("server", server).put("server_port", port).put("password", pw)
                    val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                    if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                    ob.put("tls", tls)
                    val tr = clashTransport(p, ob)
                    ProxyNode(computeNodeId(Protocol.TROJAN, server, port, pw, sni.orEmpty(), tr), subId, subName, name, Protocol.TROJAN, server, port, detectCountryCode(name), ob.toString())
                }
                else -> null
            }
            if (node != null) out.add(node)
        }
        return out.takeIf { it.isNotEmpty() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun clashTransport(p: Map<String, Any?>, ob: JSONObject): String {
        return when (p["network"]?.toString()?.lowercase()) {
            "ws" -> {
                val ws = p["ws-opts"] as? Map<String, Any?>
                val headers = ws?.get("headers") as? Map<String, Any?>
                val host = (headers?.get("Host") ?: headers?.get("host"))?.toString()
                buildTransport("ws", host, ws?.get("path")?.toString(), null, ob)
            }
            "grpc" -> {
                val grpc = p["grpc-opts"] as? Map<String, Any?>
                buildTransport("grpc", null, null, grpc?.get("grpc-service-name")?.toString(), ob)
            }
            else -> "tcp"
        }
    }

    fun detectCountryCode(name: String): String? {
        val cps = name.codePoints().toArray()
        for (i in 0 until cps.size - 1) {
            val a = cps[i]
            val b = cps[i + 1]
            if (a in 0x1F1E6..0x1F1FF && b in 0x1F1E6..0x1F1FF) {
                val c1 = ('A'.code + (a - 0x1F1E6)).toChar()
                val c2 = ('A'.code + (b - 0x1F1E6)).toChar()
                return "$c1$c2"
            }
        }
        val lower = name.lowercase()
        val map = listOf(
            "DE" to listOf("germany", "frankfurt", "berlin", "герман", "франкфурт"),
            "NL" to listOf("netherlands", "amsterdam", "нидерланд", "амстердам"),
            "FI" to listOf("finland", "helsinki", "финлянд", "хельсинки"),
            "SE" to listOf("sweden", "stockholm", "швеци", "стокгольм"),
            "US" to listOf("united states", "usa", "new york", "los angeles", "dallas", "сша"),
            "GB" to listOf("united kingdom", "london", "великобритан", "лондон"),
            "FR" to listOf("france", "paris", "франци", "париж"),
            "IT" to listOf("italy", "milan", "rome", "итали", "милан"),
            "ES" to listOf("spain", "madrid", "испани", "мадрид"),
            "CH" to listOf("switzerland", "zurich", "швейцар", "цюрих"),
            "PL" to listOf("poland", "warsaw", "польш", "варшав"),
            "AT" to listOf("austria", "vienna", "австри", "вена"),
            "CZ" to listOf("czech", "prague", "чехи", "прага"),
            "TR" to listOf("turkey", "istanbul", "турци", "стамбул"),
            "KZ" to listOf("kazakhstan", "almaty", "казахстан"),
            "LV" to listOf("latvia", "riga", "латви", "рига"),
            "SG" to listOf("singapore", "сингапур"),
            "JP" to listOf("japan", "tokyo", "япони", "токио"),
            "HK" to listOf("hong kong", "гонконг"),
            "CA" to listOf("canada", "toronto", "канада"),
            "RU" to listOf("russia", "moscow", "росси", "москва")
        )
        for ((code, kws) in map) {
            if (kws.any { lower.contains(it) }) return code
        }
        val known = setOf(
            "DE", "NL", "FI", "SE", "US", "GB", "UK", "FR", "IT", "ES", "CH",
            "PL", "AT", "CZ", "TR", "KZ", "LV", "LT", "EE", "SG", "JP", "HK", "CA", "AE", "RU"
        )
        for (tok in name.split(Regex("[^A-Za-z0-9]+"))) {
            val up = tok.uppercase()
            if (up.length == 2 && up in known) return if (up == "UK") "GB" else up
        }
        return null
    }

    fun isExcludedOrInfoNode(
        node: ProxyNode,
        excludedKeywords: List<String>,
        excludedCountries: List<String>
    ): Boolean {
        if (node.excluded) return true
        val lower = node.name.lowercase()
        if (excludedKeywords.any { kw -> kw.isNotBlank() && lower.contains(kw.lowercase()) }) return true
        if (node.countryCode != null && excludedCountries.any { it.equals(node.countryCode, ignoreCase = true) }) {
            return true
        }
        return false
    }
}
