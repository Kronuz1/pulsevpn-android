package dev.pulsevpn.android.data

import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.Yaml
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

object Parsers {

    fun computeNodeId(
        protocol: Protocol,
        server: String,
        port: Int,
        cred: String,
        sni: String,
        extra: String,
        subId: String = ""
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val prefix = if (subId.isNotEmpty()) "$subId|" else ""
        val raw = "$prefix${protocol.wire}|${server.lowercase()}|$port|$cred|${sni.lowercase()}|$extra"
        val hex = md.digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(java.util.Locale.US, it) }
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
        return runCatching { Base64.getDecoder().decode(padded) }
            .recoverCatching { Base64.getUrlDecoder().decode(padded) }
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
                    line.startsWith("ss://") -> parseShadowsocks(line, subId, subName)
                    line.startsWith("tuic://") -> parseTuic(line, subId, subName)
                    else -> null
                }
            }.getOrNull()
            if (node != null) out.add(node)
        }
        return out
    }

    private fun JSONObject.cleanStr(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    private fun sanitizeVlessFlow(raw: String?): String? {
        val cleaned = raw?.trim()?.removeSuffix("-udp443") ?: return null
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true) || cleaned.equals("none", ignoreCase = true)) {
            return null
        }
        // sing-box 1.14 only accepts xtls-rprx-vision for VLESS flow
        return if (cleaned.equals("xtls-rprx-vision", ignoreCase = true)) "xtls-rprx-vision" else null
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

    private data class ParsedUri(
        val userInfo: String,
        val host: String,
        val port: Int,
        val rawQuery: String?,
        val rawFragment: String?
    )

    private fun percentDecodePreservingPlus(raw: String): String {
        if (!raw.contains('%')) return raw
        return runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
    }

    private fun parseUriLenient(uriStr: String, defaultPort: Int = 443): ParsedUri? {
        val schemeSep = uriStr.indexOf("://")
        if (schemeSep <= 0) return null
        val withoutScheme = uriStr.substring(schemeSep + 3)
        if (withoutScheme.isEmpty()) return null

        val hashIdx = withoutScheme.indexOf('#')
        val beforeFrag = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
        val rawFrag = if (hashIdx >= 0) withoutScheme.substring(hashIdx + 1) else null

        val qIdx = beforeFrag.indexOf('?')
        val authorityAndPath = if (qIdx >= 0) beforeFrag.substring(0, qIdx) else beforeFrag
        val rawQuery = if (qIdx >= 0) beforeFrag.substring(qIdx + 1) else null

        val atIdx = authorityAndPath.lastIndexOf('@')
        if (atIdx <= 0) return null
        val rawUserInfo = authorityAndPath.substring(0, atIdx)
        val hostPortRaw = authorityAndPath.substring(atIdx + 1).substringBefore('/').trim()
        if (hostPortRaw.isEmpty()) return null

        val host: String
        val port: Int
        if (hostPortRaw.startsWith("[")) {
            val close = hostPortRaw.indexOf(']')
            if (close <= 1) return null
            host = hostPortRaw.substring(1, close).trim()
            val afterBracket = hostPortRaw.substring(close + 1)
            port = when {
                afterBracket.isEmpty() -> defaultPort
                afterBracket.startsWith(":") -> afterBracket.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
        } else {
            val colon = hostPortRaw.lastIndexOf(':')
            if (colon <= 0) {
                host = hostPortRaw
                port = defaultPort
            } else {
                host = hostPortRaw.substring(0, colon).trim()
                port = hostPortRaw.substring(colon + 1).toIntOrNull() ?: return null
            }
        }

        if (host.isEmpty() || port !in 1..65535) return null
        val userInfo = percentDecodePreservingPlus(rawUserInfo)
        if (userInfo.isEmpty()) return null
        return ParsedUri(userInfo, host, port, rawQuery, rawFrag)
    }

    private fun decodeFragment(frag: String?, fallback: String): String {
        if (frag.isNullOrBlank()) return fallback
        return percentDecodePreservingPlus(frag).trim().ifEmpty { fallback }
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
        val uri = parseUriLenient(uriStr) ?: return null
        val uuid = uri.userInfo
        val server = uri.host
        val port = uri.port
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

        sanitizeVlessFlow(params["flow"])?.let {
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
        val id = computeNodeId(Protocol.VLESS, server, port, uuid, sni.orEmpty(), "$security:$network:$trKey", subId)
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
        val uri = parseUriLenient(uriStr) ?: return null
        val password = uri.userInfo
        val server = uri.host
        val port = uri.port
        val name = decodeFragment(uri.rawFragment, "$server:$port")
        val params = parseQuery(uri.rawQuery)

        val ob = JSONObject()
            .put("type", "hysteria2")
            .put("server", server)
            .put("password", password)

        val mport = params["mport"]?.ifEmpty { null } ?: params["ports"]?.ifEmpty { null }
        if (mport != null) {
            val list = mport.split(',').mapNotNull { dev.pulsevpn.android.engine.SingBoxConfigGen.normalizePortRange(it) }
            when {
                list.isEmpty() -> ob.put("server_port", port)
                list.size == 1 && list[0].substringBefore(':') == list[0].substringAfter(':') ->
                    ob.put("server_port", list[0].substringBefore(':').toInt())
                else -> ob.put("server_ports", JSONArray(list))
            }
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

        val id = computeNodeId(Protocol.HYSTERIA2, server, port, password, sni.orEmpty(), obfs.orEmpty(), subId)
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
        val id = computeNodeId(Protocol.VMESS, server, port, uuid, sni.orEmpty(), "$tlsStr:$network:$trKey", subId)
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
        val uri = parseUriLenient(uriStr) ?: return null
        val password = uri.userInfo
        val server = uri.host
        val port = uri.port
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
        val id = computeNodeId(Protocol.TROJAN, server, port, password, sni.orEmpty(), "$network:$trKey", subId)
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

    private val validSsMethods = setOf(
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
        "none", "plain", "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
        "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "chacha20-ietf"
    )

    private fun parseShadowsocks(uriStr: String, subId: String, subName: String): ProxyNode? {
        val noScheme = uriStr.removePrefix("ss://")
        val hashIdx = noScheme.indexOf('#')
        val mainPart = if (hashIdx >= 0) noScheme.substring(0, hashIdx) else noScheme
        val rawFrag = if (hashIdx >= 0) noScheme.substring(hashIdx + 1) else null

        val qIdx = mainPart.indexOf('?')
        val authorityAndUser = if (qIdx >= 0) mainPart.substring(0, qIdx) else mainPart

        val method: String
        val password: String
        val server: String
        val port: Int

        if (authorityAndUser.contains('@')) {
            val atIdx = authorityAndUser.lastIndexOf('@')
            val userPart = authorityAndUser.substring(0, atIdx)
            val hostPort = authorityAndUser.substring(atIdx + 1)
            val decodedUser = if (userPart.contains(':')) {
                runCatching { URLDecoder.decode(userPart, "UTF-8") }.getOrDefault(userPart)
            } else {
                decodeBase64Flexible(userPart)?.toString(Charsets.UTF_8) ?: return null
            }
            val colon = decodedUser.indexOf(':')
            if (colon <= 0) return null
            method = decodedUser.substring(0, colon).trim().lowercase()
            password = decodedUser.substring(colon + 1)
            val (h, p) = splitHostPort(hostPort) ?: return null
            server = h
            port = p
        } else {
            // Legacy ss://base64(method:password@host:port)
            val decoded = decodeBase64Flexible(authorityAndUser)?.toString(Charsets.UTF_8) ?: return null
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx <= 0) return null
            val userPart = decoded.substring(0, atIdx)
            val hostPort = decoded.substring(atIdx + 1)
            val colon = userPart.indexOf(':')
            if (colon <= 0) return null
            method = userPart.substring(0, colon).trim().lowercase()
            password = userPart.substring(colon + 1)
            val (h, p) = splitHostPort(hostPort) ?: return null
            server = h
            port = p
        }

        if (method !in validSsMethods || server.isEmpty() || port !in 1..65535) return null
        val name = decodeFragment(rawFrag, "$server:$port")
        val ob = JSONObject()
            .put("type", "shadowsocks")
            .put("server", server)
            .put("server_port", port)
            .put("method", method)
            .put("password", password)

        val id = computeNodeId(Protocol.SHADOWSOCKS, server, port, "$method:$password", "", "", subId)
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.SHADOWSOCKS,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun parseTuic(uriStr: String, subId: String, subName: String): ProxyNode? {
        val uri = parseUriLenient(uriStr) ?: return null
        val userInfo = uri.userInfo
        val colon = userInfo.indexOf(':')
        val uuid = if (colon > 0) userInfo.substring(0, colon) else userInfo
        val password = if (colon > 0) userInfo.substring(colon + 1) else ""
        val server = uri.host
        val port = uri.port
        val name = decodeFragment(uri.rawFragment, "$server:$port")
        val params = parseQuery(uri.rawQuery)

        val ob = JSONObject()
            .put("type", "tuic")
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
        if (password.isNotEmpty()) ob.put("password", password)

        val cc = params["congestion_control"]?.lowercase()?.ifEmpty { null } ?: "bbr"
        ob.put("congestion_control", cc)
        val udpMode = params["udp_relay_mode"]?.lowercase()?.ifEmpty { null }
        if (udpMode == "native" || udpMode == "quic") ob.put("udp_relay_mode", udpMode)

        val sni = params["sni"]?.ifEmpty { null } ?: server
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", sni)
        val insecure = params["allow_insecure"] ?: params["allowinsecure"] ?: params["insecure"]
        if (insecure == "1" || insecure.equals("true", ignoreCase = true)) tls.put("insecure", true)
        val alpnList = params["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (!alpnList.isNullOrEmpty()) {
            tls.put("alpn", JSONArray(alpnList))
        } else {
            tls.put("alpn", JSONArray(listOf("h3")))
        }
        ob.put("tls", tls)

        val id = computeNodeId(Protocol.TUIC, server, port, "$uuid:$password", sni, cc, subId)
        return ProxyNode(
            id = id,
            subscriptionId = subId,
            subscriptionName = subName,
            name = name,
            protocol = Protocol.TUIC,
            server = server,
            port = port,
            countryCode = detectCountryCode(name),
            singboxOutboundJson = ob.toString()
        )
    }

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val clean = hostPort.trim().trimEnd('/')
        if (clean.startsWith("[")) {
            val close = clean.indexOf(']')
            if (close < 0) return null
            val host = clean.substring(1, close)
            val port = clean.substring(close + 1).removePrefix(":").toIntOrNull() ?: return null
            return host to port
        }
        val colon = clean.lastIndexOf(':')
        if (colon <= 0) return null
        val host = clean.substring(0, colon)
        val port = clean.substring(colon + 1).toIntOrNull() ?: return null
        return host to port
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
                    "shadowsocks" -> Protocol.SHADOWSOCKS
                    "tuic" -> Protocol.TUIC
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
                if (proto == Protocol.VLESS) {
                    val f = sanitizeVlessFlow(clean.cleanStr("flow"))
                    if (f != null) clean.put("flow", f) else clean.remove("flow")
                }
                out.add(
                    ProxyNode(
                        id = computeNodeId(proto, server, port, cred, sni, tr, subId),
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
                server = vnext.cleanStr("address").takeIf { it.isNotEmpty() } ?: return null
                port = vnext.optInt("port", 443)
                val user = vnext.optJSONArray("users")?.optJSONObject(0) ?: return null
                cred = user.cleanStr("id").takeIf { it.isNotEmpty() } ?: return null
                proto = Protocol.VLESS
                ob.put("type", "vless").put("server", server).put("server_port", port)
                    .put("uuid", cred).put("packet_encoding", "xudp")
                sanitizeVlessFlow(user.cleanStr("flow"))?.let { ob.put("flow", it) }
            }
            "vmess" -> {
                val vnext = settings.optJSONArray("vnext")?.optJSONObject(0) ?: return null
                server = vnext.cleanStr("address").takeIf { it.isNotEmpty() } ?: return null
                port = vnext.optInt("port", 443)
                val user = vnext.optJSONArray("users")?.optJSONObject(0) ?: return null
                cred = user.cleanStr("id").takeIf { it.isNotEmpty() } ?: return null
                proto = Protocol.VMESS
                ob.put("type", "vmess").put("server", server).put("server_port", port)
                    .put("uuid", cred)
                    .put("alter_id", user.optInt("alterId", 0))
                    .put("security", user.cleanStr("security").ifEmpty { "auto" })
            }
            "trojan" -> {
                val srv = settings.optJSONArray("servers")?.optJSONObject(0) ?: return null
                server = srv.cleanStr("address").takeIf { it.isNotEmpty() } ?: return null
                port = srv.optInt("port", 443)
                cred = srv.cleanStr("password").takeIf { it.isNotEmpty() } ?: return null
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

            when (stream.cleanStr("security").lowercase()) {
                "reality" -> {
                    val rs = stream.optJSONObject("realitySettings") ?: return null
                    val pbk = rs.cleanStr("publicKey").takeIf { it.isNotEmpty() } ?: return null
                    val sni = rs.cleanStr("serverName").ifEmpty { server }
                    sniKey = sni
                    val fp = rs.cleanStr("fingerprint").ifEmpty { "chrome" }
                    val reality = JSONObject().put("enabled", true).put("public_key", pbk)
                    rs.cleanStr("shortId").takeIf { it.isNotEmpty() }?.let { reality.put("short_id", it) }
                    ob.put(
                        "tls",
                        JSONObject().put("enabled", true).put("server_name", sni)
                            .put("reality", reality)
                            .put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
                    )
                }
                "tls" -> {
                    val ts = stream.optJSONObject("tlsSettings")
                    val sni = ts?.cleanStr("serverName")?.ifEmpty { null } ?: server
                    sniKey = sni
                    val tls = JSONObject().put("enabled", true).put("server_name", sni)
                    if (ts?.optBoolean("allowInsecure", false) == true) tls.put("insecure", true)
                    ts?.optJSONArray("alpn")?.takeIf { it.length() > 0 }?.let { tls.put("alpn", it) }
                    ts?.cleanStr("fingerprint")?.takeIf { it.isNotEmpty() }?.let {
                        tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
                    }
                    ob.put("tls", tls)
                }
            }
        }

        return ProxyNode(
            id = computeNodeId(proto, server, port, cred, sniKey, netKey, subId),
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
                    sanitizeVlessFlow(p["flow"]?.toString())?.let { ob.put("flow", it) }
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
                    ProxyNode(computeNodeId(Protocol.VLESS, server, port, uuid, sni.orEmpty(), tr, subId), subId, subName, name, Protocol.VLESS, server, port, detectCountryCode(name), ob.toString())
                }
                "hysteria2" -> {
                    val pw = p["password"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val sni = p["sni"]?.toString()?.ifEmpty { null }
                    ob.put("type", "hysteria2").put("server", server).put("server_port", port).put("password", pw)
                    val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                    if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                    ob.put("tls", tls)
                    ProxyNode(computeNodeId(Protocol.HYSTERIA2, server, port, pw, sni.orEmpty(), "", subId), subId, subName, name, Protocol.HYSTERIA2, server, port, detectCountryCode(name), ob.toString())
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
                    ProxyNode(computeNodeId(Protocol.VMESS, server, port, uuid, sni.orEmpty(), tr, subId), subId, subName, name, Protocol.VMESS, server, port, detectCountryCode(name), ob.toString())
                }
                "trojan" -> {
                    val pw = p["password"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val sni = p["sni"]?.toString()?.ifEmpty { null }
                    ob.put("type", "trojan").put("server", server).put("server_port", port).put("password", pw)
                    val tls = JSONObject().put("enabled", true).put("server_name", sni ?: server)
                    if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                    ob.put("tls", tls)
                    val tr = clashTransport(p, ob)
                    ProxyNode(computeNodeId(Protocol.TROJAN, server, port, pw, sni.orEmpty(), tr, subId), subId, subName, name, Protocol.TROJAN, server, port, detectCountryCode(name), ob.toString())
                }
                "ss", "shadowsocks" -> {
                    val cipher = p["cipher"]?.toString()?.lowercase()?.takeIf { it in validSsMethods } ?: continue
                    val pw = p["password"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    ob.put("type", "shadowsocks").put("server", server).put("server_port", port)
                        .put("method", cipher).put("password", pw)
                    ProxyNode(computeNodeId(Protocol.SHADOWSOCKS, server, port, "$cipher:$pw", "", "", subId), subId, subName, name, Protocol.SHADOWSOCKS, server, port, detectCountryCode(name), ob.toString())
                }
                "tuic" -> {
                    val uuid = p["uuid"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    val pw = p["password"]?.toString().orEmpty()
                    val sni = p["sni"]?.toString()?.ifEmpty { null } ?: server
                    val cc = p["congestion-controller"]?.toString()?.ifEmpty { null } ?: "bbr"
                    ob.put("type", "tuic").put("server", server).put("server_port", port)
                        .put("uuid", uuid).put("congestion_control", cc)
                    if (pw.isNotEmpty()) ob.put("password", pw)
                    val tls = JSONObject().put("enabled", true).put("server_name", sni)
                        .put("alpn", JSONArray(listOf("h3")))
                    if (p["skip-cert-verify"] == true) tls.put("insecure", true)
                    ob.put("tls", tls)
                    ProxyNode(computeNodeId(Protocol.TUIC, server, port, "$uuid:$pw", sni, cc, subId), subId, subName, name, Protocol.TUIC, server, port, detectCountryCode(name), ob.toString())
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

    private val legacyOverbroadKeywords = setOf("t.me", "telegram", "канал", "подпис", "website")
    private val dummyInfoHosts = setOf("127.0.0.1", "0.0.0.0", "localhost", "::1", "example.com")
    private val nonBypassAutoKeywords = listOf(
        "резервный доступ",
        "банки",
        "yt✕",
        "tg✕",
        "yt✗",
        "tg✗",
        "yt❌",
        "tg❌",
        "no yt",
        "no tg"
    )

    fun isExcludedOrInfoNode(
        node: ProxyNode,
        excludedKeywords: List<String>,
        excludedCountries: List<String>
    ): Boolean {
        if (node.excluded) return true
        if (node.server.lowercase() in dummyInfoHosts) return true
        val lower = node.name.lowercase()
        val effectiveKeywords = excludedKeywords.filter { it.trim().lowercase() !in legacyOverbroadKeywords }
        if (effectiveKeywords.any { kw -> kw.isNotBlank() && lower.contains(kw.lowercase()) }) return true
        if (node.countryCode != null && excludedCountries.any { it.equals(node.countryCode, ignoreCase = true) }) {
            return true
        }
        return false
    }

    /**
     * Filters out non-bypass Russian exit nodes (like `🇷🇺 YT✕ TG✕` or `❤️‍🩹 Резервный доступ (банки)`)
     * from autopilot selection unless the user explicitly added "RU" to `preferredCountries` or pinned the node.
     * Note: real Russian-entry cascade nodes (`Каскад` / `Cascade` / `Relay`) are KEPT!
     */
    fun isNonBypassAutoNode(node: ProxyNode, preferredCountries: List<String>): Boolean {
        if (node.pinned) return false
        val lower = node.name.lowercase()
        if (nonBypassAutoKeywords.any { lower.contains(it) }) return true
        val wantsRu = preferredCountries.any { it.equals("RU", ignoreCase = true) }
        if (!wantsRu && node.countryCode.equals("RU", ignoreCase = true)) {
            val isCascade = lower.contains("каскад") || lower.contains("cascade") || lower.contains("relay") || lower.contains("→")
            if (!isCascade) return true
        }
        return false
    }

    /**
     * Reconstructs a standard shareable URI (vless://, hysteria2://, vmess://, trojan://, ss://, tuic://)
     * from a node's sing-box outbound JSON for clipboard sharing & QR code generation.
     */
    fun buildShareUri(node: ProxyNode): String = runCatching {
        val ob = JSONObject(node.singboxOutboundJson)
        val server = ob.optString("server", node.server)
        val hostFmt = if (server.contains(':') && !server.startsWith("[")) "[$server]" else server
        val port = ob.optInt("server_port", node.port)
        val frag = urlEnc(node.name)
        val tls = ob.optJSONObject("tls")
        val tr = ob.optJSONObject("transport")

        when (node.protocol) {
            Protocol.VLESS -> {
                val uuid = ob.optString("uuid")
                val q = mutableListOf<String>()
                val net = tr?.optString("type")?.ifEmpty { null } ?: "tcp"
                q.add("type=$net")
                ob.optString("flow").takeIf { it.isNotEmpty() }?.let { q.add("flow=${urlEnc(it)}") }
                if (tls != null && tls.optBoolean("enabled", false)) {
                    val reality = tls.optJSONObject("reality")
                    if (reality != null && reality.optBoolean("enabled", false)) {
                        q.add("security=reality")
                        reality.optString("public_key").takeIf { it.isNotEmpty() }?.let { q.add("pbk=${urlEnc(it)}") }
                        reality.optString("short_id").takeIf { it.isNotEmpty() }?.let { q.add("sid=${urlEnc(it)}") }
                    } else {
                        q.add("security=tls")
                    }
                    tls.optString("server_name").takeIf { it.isNotEmpty() }?.let { q.add("sni=${urlEnc(it)}") }
                    tls.optJSONObject("utls")?.optString("fingerprint")?.takeIf { it.isNotEmpty() }?.let { q.add("fp=${urlEnc(it)}") }
                    if (tls.optBoolean("insecure", false)) q.add("allowInsecure=1")
                    tls.optJSONArray("alpn")?.takeIf { it.length() > 0 }?.let { arr ->
                        val joined = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }.joinToString(",")
                        if (joined.isNotEmpty()) q.add("alpn=${urlEnc(joined)}")
                    }
                } else {
                    q.add("security=none")
                }
                appendTransportParams(tr, q)
                "vless://$uuid@$hostFmt:$port?${q.joinToString("&")}#$frag"
            }
            Protocol.HYSTERIA2 -> {
                val pw = urlEnc(ob.optString("password"))
                val q = mutableListOf<String>()
                tls?.optString("server_name")?.takeIf { it.isNotEmpty() }?.let { q.add("sni=${urlEnc(it)}") }
                if (tls?.optBoolean("insecure", false) == true) q.add("insecure=1")
                ob.optJSONObject("obfs")?.let { o ->
                    o.optString("type").takeIf { it.isNotEmpty() }?.let { q.add("obfs=${urlEnc(it)}") }
                    o.optString("password").takeIf { it.isNotEmpty() }?.let { q.add("obfs-password=${urlEnc(it)}") }
                }
                val qs = if (q.isNotEmpty()) "?${q.joinToString("&")}" else ""
                "hysteria2://$pw@$hostFmt:$port$qs#$frag"
            }
            Protocol.TROJAN -> {
                val pw = urlEnc(ob.optString("password"))
                val q = mutableListOf<String>()
                val net = tr?.optString("type")?.ifEmpty { null } ?: "tcp"
                if (net != "tcp") q.add("type=$net")
                tls?.optString("server_name")?.takeIf { it.isNotEmpty() }?.let { q.add("sni=${urlEnc(it)}") }
                if (tls?.optBoolean("insecure", false) == true) q.add("allowInsecure=1")
                appendTransportParams(tr, q)
                val qs = if (q.isNotEmpty()) "?${q.joinToString("&")}" else ""
                "trojan://$pw@$hostFmt:$port$qs#$frag"
            }
            Protocol.VMESS -> {
                val v = JSONObject()
                    .put("v", "2")
                    .put("ps", node.name)
                    .put("add", server)
                    .put("port", port.toString())
                    .put("id", ob.optString("uuid"))
                    .put("aid", ob.optInt("alter_id", 0).toString())
                    .put("scy", ob.optString("security", "auto"))
                    .put("net", tr?.optString("type")?.ifEmpty { null } ?: "tcp")
                    .put("type", "none")
                    .put("tls", if (tls?.optBoolean("enabled", false) == true) "tls" else "")
                tls?.optString("server_name")?.takeIf { it.isNotEmpty() }?.let { v.put("sni", it) }
                if (tr != null) {
                    tr.optString("path").takeIf { it.isNotEmpty() }?.let { v.put("path", it) }
                    val h = tr.optJSONObject("headers")?.optString("Host")?.ifEmpty { null }
                        ?: tr.optString("host").ifEmpty { null }
                    if (h != null) v.put("host", h)
                }
                val b64 = Base64.getEncoder().encodeToString(v.toString().toByteArray(Charsets.UTF_8))
                "vmess://$b64"
            }
            Protocol.SHADOWSOCKS -> {
                val creds = "${ob.optString("method")}:${ob.optString("password")}"
                val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(creds.toByteArray(Charsets.UTF_8))
                "ss://$b64@$hostFmt:$port#$frag"
            }
            Protocol.TUIC -> {
                val uuid = urlEnc(ob.optString("uuid"))
                val pw = urlEnc(ob.optString("password"))
                val q = mutableListOf<String>()
                ob.optString("congestion_control").takeIf { it.isNotEmpty() }?.let { q.add("congestion_control=$it") }
                tls?.optString("server_name")?.takeIf { it.isNotEmpty() }?.let { q.add("sni=${urlEnc(it)}") }
                if (tls?.optBoolean("insecure", false) == true) q.add("allow_insecure=1")
                q.add("alpn=h3")
                "tuic://$uuid:$pw@$hostFmt:$port?${q.joinToString("&")}#$frag"
            }
        }
    }.getOrElse { node.singboxOutboundJson }

    private fun appendTransportParams(tr: JSONObject?, q: MutableList<String>) {
        if (tr == null) return
        when (tr.optString("type").lowercase()) {
            "ws" -> {
                tr.optString("path").takeIf { it.isNotEmpty() }?.let { q.add("path=${urlEnc(it)}") }
                tr.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotEmpty() }?.let { q.add("host=${urlEnc(it)}") }
            }
            "grpc" -> {
                tr.optString("service_name").takeIf { it.isNotEmpty() }?.let { q.add("serviceName=${urlEnc(it)}") }
            }
            "httpupgrade" -> {
                tr.optString("path").takeIf { it.isNotEmpty() }?.let { q.add("path=${urlEnc(it)}") }
                tr.optString("host").takeIf { it.isNotEmpty() }?.let { q.add("host=${urlEnc(it)}") }
            }
        }
    }

    private fun urlEnc(s: String): String =
        runCatching { URLEncoder.encode(s, "UTF-8").replace("+", "%20") }.getOrDefault(s)
}
