package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.model.NodeServiceReport
import dev.pulsevpn.android.model.ServiceProbeResult
import dev.pulsevpn.android.util.SecurityUtils.applyLocalProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ServiceProbeSpec(
    val id: String,
    val label: String,
    val url: String,
    val timeoutMs: Int = 2500,
    val rejectHttpCodes: Set<Int> = setOf(407, 451, 500, 502, 503, 504)
)

object ServiceChecker {
    private const val CACHE_TTL_SEC = 180L
    private const val ZERO_SERVICE_PENALTY_TTL_SEC = 300L

    val allServices: List<ServiceProbeSpec> = listOf(
        ServiceProbeSpec(
            id = "youtube",
            label = "YouTube",
            url = "https://www.youtube.com/generate_204",
            timeoutMs = 2500,
            rejectHttpCodes = setOf(403, 407, 451, 500, 502, 503, 504)
        ),
        ServiceProbeSpec(
            id = "telegram",
            label = "Telegram",
            url = "https://api.telegram.org/",
            timeoutMs = 2500
        ),
        ServiceProbeSpec(
            id = "tiktok",
            label = "TikTok",
            // Mobile API edge avoids web-WAF 403 challenges on datacenter VPN IPs while testing real TikTok reachability
            url = "https://www.tiktokv.com/",
            timeoutMs = 2800
        ),
        ServiceProbeSpec(
            id = "instagram",
            label = "Instagram",
            url = "https://www.instagram.com/favicon.ico",
            timeoutMs = 2800
        ),
        ServiceProbeSpec(
            id = "discord",
            label = "Discord",
            url = "https://discord.com/api/v10/gateway",
            timeoutMs = 2500,
            rejectHttpCodes = setOf(403, 407, 451, 500, 502, 503, 504)
        ),
        ServiceProbeSpec(
            id = "ai",
            label = "ChatGPT",
            url = "https://chatgpt.com/robots.txt",
            timeoutMs = 2800,
            rejectHttpCodes = setOf(403, 407, 451, 500, 502, 503, 504)
        )
    )

    private val byId = allServices.associateBy { it.id }
    private val cache = ConcurrentHashMap<String, NodeServiceReport>()

    fun resolveSpecs(serviceIds: List<String>): List<ServiceProbeSpec> =
        serviceIds.mapNotNull { byId[it.lowercase()] }.distinctBy { it.id }

    internal fun isAcceptableHttpCode(spec: ServiceProbeSpec, code: Int): Boolean {
        if (code in spec.rejectHttpCodes) return false
        return code in 200..499
    }

    fun getCachedReport(nodeId: String, requiredIds: List<String>, nowSec: Long = System.currentTimeMillis() / 1000): NodeServiceReport? {
        val rep = cache[nodeId] ?: return null
        val ttl = if (rep.results.isNotEmpty() && rep.passedCount == 0) ZERO_SERVICE_PENALTY_TTL_SEC else CACHE_TTL_SEC
        if (nowSec - rep.checkedAtSec > ttl) return null
        val want = requiredIds.map { it.lowercase() }.toSet()
        val have = rep.results.map { it.serviceId }.toSet()
        return if (want.all { it in have }) rep else null
    }

    /**
     * Returns true when [nodeId] recently failed ALL required services (0/N), e.g. a Russian
     * bank-only relay that answers cp.cloudflare.com quickly but blocks YouTube/Telegram/TikTok.
     */
    fun isCachedZeroServices(nodeId: String, requiredIds: List<String>, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val rep = getCachedReport(nodeId, requiredIds, nowSec) ?: return false
        return rep.results.isNotEmpty() && rep.passedCount == 0
    }

    /**
     * Returns true when [nodeId] has a fresh cached passing service report (allOk or >= 50% services OK).
     */
    fun isCachedPassingServices(nodeId: String, requiredIds: List<String>, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        val rep = getCachedReport(nodeId, requiredIds, nowSec) ?: return false
        return rep.results.isNotEmpty() && (rep.allOk || rep.passedCount * 2 >= rep.results.size)
    }

    /**
     * Snapshot of node IDs with fresh passing service reports (for zero-cost subscription health ranking).
     */
    fun getCachedPassingNodeIds(requiredIds: List<String>, nowSec: Long = System.currentTimeMillis() / 1000): Set<String> {
        if (requiredIds.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for ((id, _) in cache) {
            if (isCachedPassingServices(id, requiredIds, nowSec)) out.add(id)
        }
        return out
    }

    internal fun putCachedReportForTest(report: NodeServiceReport) {
        cache[report.nodeId] = report
    }

    fun invalidate(nodeId: String? = null) {
        if (nodeId == null) cache.clear() else cache.remove(nodeId)
    }

    /**
     * Checks a specific outbound [nodeId] against all [serviceIds] in parallel via Clash API
     * (without switching the active proxy or disrupting active user traffic!).
     */
    suspend fun checkNodeViaClashApi(
        api: ClashApiClient,
        nodeId: String,
        serviceIds: List<String>,
        useCache: Boolean = true
    ): NodeServiceReport = withContext(Dispatchers.IO) {
        val specs = resolveSpecs(serviceIds)
        val now = System.currentTimeMillis() / 1000
        if (specs.isEmpty()) {
            return@withContext NodeServiceReport(nodeId, emptyList(), now)
        }
        if (useCache) {
            getCachedReport(nodeId, serviceIds, now)?.let { return@withContext it }
        }
        val results = coroutineScope {
            specs.map { spec ->
                async {
                    val res = api.testDelay(nodeId, spec.url, timeoutMs = spec.timeoutMs)
                    res.fold(
                        onSuccess = { ms -> ServiceProbeResult(spec.id, spec.label, ok = true, latencyMs = ms) },
                        onFailure = { ServiceProbeResult(spec.id, spec.label, ok = false) }
                    )
                }
            }.awaitAll()
        }
        val report = NodeServiceReport(nodeId, results, now)
        cache[nodeId] = report
        report
    }

    /**
     * Checks the currently active tunnel node via OkHttp through the authenticated local proxy,
     * inspecting HTTP status codes (catches geo-blocks 451 / proxy 502 / YouTube/ChatGPT 403
     * without falsely rejecting datacenter web WAFs on TikTok/Telegram).
     */
    suspend fun checkActiveViaLocalProxy(
        proxy: LocalProxyConfig,
        nodeId: String,
        serviceIds: List<String>
    ): NodeServiceReport = withContext(Dispatchers.IO) {
        val specs = resolveSpecs(serviceIds)
        val now = System.currentTimeMillis() / 1000
        if (specs.isEmpty()) {
            return@withContext NodeServiceReport(nodeId, emptyList(), now)
        }
        val client = OkHttpClient.Builder()
            .applyLocalProxy(proxy)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

        val results = coroutineScope {
            specs.map { spec ->
                async {
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        val req = Request.Builder()
                            .url(spec.url)
                            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            val ms = (System.currentTimeMillis() - t0).toInt().coerceAtLeast(1)
                            val ok = isAcceptableHttpCode(spec, resp.code)
                            ServiceProbeResult(spec.id, spec.label, ok = ok, latencyMs = if (ok) ms else null, httpCode = resp.code)
                        }
                    }.getOrElse {
                        ServiceProbeResult(spec.id, spec.label, ok = false)
                    }
                }
            }.awaitAll()
        }
        val report = NodeServiceReport(nodeId, results, now)
        cache[nodeId] = report
        report
    }

    /**
     * Ranks candidate nodes by service reachability first:
     * 1) All required services OK (`allOk`)
     * 2) Highest `passedCount`
     * 3) Lowest average service latency
     */
    fun pickBestByServiceReports(reports: List<NodeServiceReport>): NodeServiceReport? =
        reports.sortedWith(
            compareByDescending<NodeServiceReport> { it.allOk }
                .thenByDescending { it.passedCount }
                .thenBy { it.avgLatencyMs ?: Int.MAX_VALUE }
        ).firstOrNull()
}
