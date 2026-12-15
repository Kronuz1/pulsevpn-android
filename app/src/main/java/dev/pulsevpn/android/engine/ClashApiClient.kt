package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.LiveConnection
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ClashApiClient(port: Int, private val secret: String) {
    private val baseUrl = "http://127.0.0.1:$port"
    private val http = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private fun auth() = "Bearer $secret"

    fun isReady(): Boolean = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/version")
            .header("Authorization", auth())
            .build()
        http.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    fun selectProxy(group: String, outboundTag: String): Result<Unit> = runCatching {
        val body = JSONObject().put("name", outboundTag).toString()
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$baseUrl/proxies/${enc(group)}")
            .header("Authorization", auth())
            .put(body)
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Clash API PUT /proxies failed: HTTP ${resp.code}")
        }
    }

    fun testDelay(outboundTag: String, testUrl: String, timeoutMs: Int = 3200): Result<Int> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/proxies/${enc(outboundTag)}/delay?url=${enc(testUrl)}&timeout=$timeoutMs")
            .header("Authorization", auth())
            .build()
        val callClient = http.newBuilder()
            .callTimeout((timeoutMs + 1500).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout((timeoutMs + 1200).toLong(), TimeUnit.MILLISECONDS)
            .build()
        callClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val delay = JSONObject(resp.body?.string().orEmpty()).optInt("delay", 0)
            if (delay <= 0) error("Zero delay")
            delay
        }
    }

    fun closeAllConnections() {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/connections")
                .header("Authorization", auth())
                .delete()
                .build()
            http.newCall(req).execute().close()
        }
    }

    data class ConnectionsSnapshot(
        val connections: List<LiveConnection>,
        val totalUp: Long,
        val totalDown: Long
    )

    fun getConnections(): Result<ConnectionsSnapshot> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/connections")
            .header("Authorization", auth())
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val root = JSONObject(resp.body?.string().orEmpty())
            val totalUp = root.optLong("uploadTotal", 0L)
            val totalDown = root.optLong("downloadTotal", 0L)
            val arr = root.optJSONArray("connections")
            val list = mutableListOf<LiveConnection>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val meta = item.optJSONObject("metadata")
                    val host = meta?.optString("host")?.ifEmpty { null }
                        ?: meta?.optString("destinationIP").orEmpty()
                    val port = meta?.optString("destinationPort").orEmpty()
                    val net = meta?.optString("network") ?: "tcp"
                    val rule = item.optString("rule")
                    val payload = item.optString("rulePayload")
                    val fullRule = if (payload.isNotEmpty()) "$rule ($payload)" else rule
                    val chains = item.optJSONArray("chains")
                    var isDirect = false
                    if (chains != null) {
                        for (c in 0 until chains.length()) {
                            if (chains.optString(c).equals("direct", ignoreCase = true)) {
                                isDirect = true
                            }
                        }
                    }
                    list.add(
                        LiveConnection(
                            id = item.optString("id"),
                            host = host,
                            destinationPort = port,
                            network = net,
                            rule = fullRule.ifEmpty { "final" },
                            isDirect = isDirect,
                            upload = item.optLong("upload", 0L),
                            download = item.optLong("download", 0L)
                        )
                    )
                }
            }
            ConnectionsSnapshot(list, totalUp, totalDown)
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
