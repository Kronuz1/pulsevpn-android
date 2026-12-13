package dev.pulsevpn.android.engine

import dev.pulsevpn.android.data.Parsers
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.ScanProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class AutoSelector(
    private val db: PulseDb,
    private val singboxBin: File,
    private val runtimeDir: File,
    private val onLog: (String, String, String) -> Unit
) {
    private val _scanProgress = MutableStateFlow(ScanProgress())
    val scanProgress: StateFlow<ScanProgress> = _scanProgress

    private val scanMutex = Mutex()
    private val betterStreak = HashMap<String, Int>()

    @Volatile private var cancelScanRequested = false
    @Volatile private var activeScannerProc: Process? = null

    fun cancelScan() {
        cancelScanRequested = true
        runCatching { activeScannerProc?.destroyForcibly() }
    }

    companion object {
        private const val BATCH_SIZE = 100
        private const val CONCURRENT_PROBES = 36
        private const val TCP_PREFILTER_CONCURRENCY = 96
        private const val TCP_PREFILTER_TIMEOUT_MS = 750
        private const val SMART_TARGET_ALIVE = 45
        private const val SMART_MAX_PHASE2_CANDIDATES = 300

        fun computeScore(latencyMs: Int, jitterMs: Int, successRate: Float): Float {
            val penalty = (1f - successRate.coerceIn(0f, 1f)) * 500f
            return latencyMs + jitterMs * 1.5f + penalty
        }

        /**
         * Avoid double-TLS overhead during URL-test (VPN tunnel itself is already encrypted).
         * Converts legacy default HTTPS generate_204 URLs to HTTP for true RTT (matches Throne/NekoBox).
         */
        fun normalizeProbeUrl(url: String): String = when (url.trim()) {
            "https://www.gstatic.com/generate_204" -> "http://www.gstatic.com/generate_204"
            "https://cp.cloudflare.com/generate_204" -> "http://cp.cloudflare.com/generate_204"
            else -> url.trim().ifEmpty { "http://cp.cloudflare.com/generate_204" }
        }
    }

    fun buildActivePool(settings: AppSettings): List<ProxyNode> {
        val now = System.currentTimeMillis() / 1000
        val poolLimit = settings.autoSelect.poolSize.coerceIn(5, 50)
        val all = db.listNodes(onlyEnabledSubs = true)

        val preferredSet = settings.autoSelect.preferredCountries.map { it.uppercase() }.toSet()
        fun effectiveScore(n: ProxyNode): Float {
            val cc = n.countryCode?.uppercase()
            val prefBonus = if (preferredSet.isNotEmpty() && cc != null && cc in preferredSet) -120f else 0f
            return n.score + prefBonus
        }

        val candidates = all.filter { n ->
            if (settings.selectedNodeId == n.id) return@filter true
            if (Parsers.isExcludedOrInfoNode(n, settings.autoSelect.excludedKeywords, settings.autoSelect.excludedCountries)) {
                return@filter false
            }
            if (n.cooldownUntil != null && n.cooldownUntil > now && !n.pinned) return@filter false
            true
        }.sortedWith(
            compareByDescending<ProxyNode> { it.pinned }
                .thenByDescending { it.alive }
                .thenBy { effectiveScore(it) }
        ).toMutableList()

        val pool = mutableListOf<ProxyNode>()
        val perSub = HashMap<String, Int>()
        val overflow = mutableListOf<ProxyNode>()

        settings.selectedNodeId?.let { selId ->
            val idx = candidates.indexOfFirst { it.id == selId }
            if (idx >= 0) {
                val n = candidates.removeAt(idx)
                perSub[n.subscriptionId] = (perSub[n.subscriptionId] ?: 0) + 1
                pool.add(n)
            }
        }

        val maxPerSub = (poolLimit / 3).coerceAtLeast(4)
        for (n in candidates) {
            if (pool.size >= poolLimit) break
            val cnt = perSub[n.subscriptionId] ?: 0
            if (n.pinned || cnt < maxPerSub) {
                perSub[n.subscriptionId] = cnt + 1
                pool.add(n)
            } else {
                overflow.add(n)
            }
        }
        for (n in overflow) {
            if (pool.size >= poolLimit) break
            pool.add(n)
        }
        return pool
    }

    private fun tcpPingMs(host: String, port: Int): Int? = runCatching {
        val start = System.currentTimeMillis()
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), TCP_PREFILTER_TIMEOUT_MS)
            (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
        }
    }.getOrNull()

    /**
     * Ultra-fast two-phase scanner for 1500+ nodes:
     * Phase 1: Parallel TCP pre-filter (80 sockets, 1.1s timeout) drops ~70-80% dead TCP servers
     *          in ~4-7 seconds and sorts surviving candidates fastest-first. UDP protocols (HY2/TUIC)
     *          go straight into Phase 2.
     * Phase 2: Real sing-box URL-test in chunks of 60 with dual-URL fallback (Cloudflare -> Google).
     *          Calls [onQuickReady] as soon as the first batch yields live nodes so VPN can connect
     *          immediately while the rest continues scanning in the background!
     */
    suspend fun scanAllNodes(
        settings: AppSettings,
        onlySubId: String? = null,
        onQuickReady: (suspend () -> Unit)? = null
    ): ScanProgress = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            cancelScanRequested = false
            if (!singboxBin.exists()) {
                val p = ScanProgress(false, "libsingbox.so не найден", 0, 0, 0)
                _scanProgress.value = p
                return@withContext p
            }

            val targets = db.listNodes(onlyEnabledSubs = onlySubId == null).filter { n ->
                if (onlySubId != null && n.subscriptionId != onlySubId) return@filter false
                !Parsers.isExcludedOrInfoNode(n, settings.autoSelect.excludedKeywords, settings.autoSelect.excludedCountries)
            }
            val totalAll = targets.size
            if (totalAll == 0) {
                val p = ScanProgress(false, "Нет узлов", 0, 0, 0)
                _scanProgress.value = p
                return@withContext p
            }

            val now = System.currentTimeMillis() / 1000
            var candidates: List<ProxyNode> = targets

            // Phase 1: Fast TCP Pre-Filter when scanning > 45 nodes
            if (totalAll > 45) {
                val udpNodes = targets.filter { it.protocol == Protocol.HYSTERIA2 || it.protocol == Protocol.TUIC }
                val tcpNodes = targets.filter { it.protocol != Protocol.HYSTERIA2 && it.protocol != Protocol.TUIC }

                _scanProgress.value = ScanProgress(true, "Быстрый TCP-фильтр $totalAll узлов...", 0, totalAll, 0)
                onLog("info", "selector", "Фаза 1: быстрый TCP-фильтр ${tcpNodes.size} узлов (+${udpNodes.size} UDP)")

                val tcpSem = Semaphore(TCP_PREFILTER_CONCURRENCY)
                val tcpDone = AtomicInteger(0)
                val tcpAlive = AtomicInteger(0)

                val tcpResults = coroutineScope {
                    tcpNodes.map { node ->
                        async {
                            tcpSem.withPermit {
                                if (cancelScanRequested) return@withPermit node to null
                                val ms = tcpPingMs(node.server, node.port)
                                val done = tcpDone.incrementAndGet()
                                if (ms != null) tcpAlive.incrementAndGet()
                                if (done % 40 == 0 || done == tcpNodes.size) {
                                    _scanProgress.value = ScanProgress(
                                        true,
                                        "TCP-фильтр: $done/${tcpNodes.size} (${tcpAlive.get()} откл.)",
                                        done,
                                        totalAll,
                                        0
                                    )
                                }
                                node to ms
                            }
                        }
                    }.awaitAll()
                }

                if (!cancelScanRequested) {
                    val aliveTcp = tcpResults.filter { it.second != null }
                        .sortedBy { it.second!! }
                        .map { it.first }
                    val deadTcp = tcpResults.filter { it.second == null }.map { it.first }

                    if (aliveTcp.isNotEmpty() || udpNodes.isNotEmpty()) {
                        if (deadTcp.isNotEmpty()) {
                            db.batchUpdateScanResults(
                                deadTcp.map { PulseDb.ScanUpdate(it.id, false, null, 99999f, now) }
                            )
                        }
                        // Put fastest TCP nodes + UDP nodes first (diversified across subscriptions)
                        // and cap Phase 2 to top candidates so 1500-node lists finish in ~15s instead of 3 min!
                        val interleaved = mutableListOf<ProxyNode>()
                        val perSubFast = HashMap<String, Int>()
                        val restTcp = mutableListOf<ProxyNode>()
                        for (n in aliveTcp) {
                            val cnt = perSubFast[n.subscriptionId] ?: 0
                            if (cnt < 25) {
                                perSubFast[n.subscriptionId] = cnt + 1
                                interleaved.add(n)
                            } else {
                                restTcp.add(n)
                            }
                        }
                        // Insert UDP nodes (HY2/TUIC) right after top 35 fastest TCP nodes
                        val topFirst = interleaved.take(35)
                        val remaining = interleaved.drop(35) + restTcp
                        val combined = topFirst + udpNodes + remaining
                        candidates = if (onlySubId == null && combined.size > SMART_MAX_PHASE2_CANDIDATES) {
                            combined.take(SMART_MAX_PHASE2_CANDIDATES)
                        } else {
                            combined
                        }
                        onLog("info", "selector", "TCP-фильтр отсеял ${deadTcp.size} мёртвых; проверяем Топ-${candidates.size} быстрейших")
                    }
                }
            }

            if (cancelScanRequested) {
                val p = ScanProgress(false, "Остановлено", 0, totalAll, 0)
                _scanProgress.value = p
                return@withContext p
            }

            // Phase 2: Real sing-box URL-test on surviving candidates (fastest first)
            val totalPhase2 = candidates.size
            _scanProgress.value = ScanProgress(true, "Проверка $totalPhase2 кандидатов...", 0, totalPhase2, 0)
            runtimeDir.mkdirs()

            val scannerPort = settings.clashApiPort + 73
            val secret = "pulse-android-scan"
            var tested = 0
            var alive = 0
            var quickNotified = false
            val chunks = candidates.chunked(BATCH_SIZE)

            for ((idx, chunk) in chunks.withIndex()) {
                if (cancelScanRequested) break
                _scanProgress.value = ScanProgress(
                    true,
                    "Пакет ${idx + 1}/${chunks.size} ($tested/$totalPhase2)",
                    tested,
                    totalPhase2,
                    alive
                )

                val validChunk = filterValidBatch(
                    chunk.filter { runCatching { SingBoxConfigGen.sanitizeAndValidateOutbound(org.json.JSONObject(it.singboxOutboundJson)) != null }.getOrDefault(false) },
                    scannerPort,
                    secret
                )
                if (validChunk.isNotEmpty() && !cancelScanRequested) {
                    val cfgFile = File(runtimeDir, "scanner_config.json")
                    cfgFile.writeText(SingBoxConfigGen.generateScannerConfig(validChunk, scannerPort, secret))

                    val proc = runCatching {
                        ProcessBuilder(singboxBin.absolutePath, "run", "-c", cfgFile.absolutePath)
                            .directory(runtimeDir)
                            .redirectErrorStream(true)
                            .start()
                    }.getOrNull()

                    if (proc != null) {
                        activeScannerProc = proc
                        try {
                            val api = ClashApiClient(scannerPort, secret)
                            var ready = false
                            repeat(20) {
                                if (cancelScanRequested) return@repeat
                                if (!ready && api.isReady()) ready = true
                                if (!ready) delay(120)
                            }

                            if (ready && !cancelScanRequested) {
                                val sem = Semaphore(CONCURRENT_PROBES)
                                val ts = System.currentTimeMillis() / 1000
                                val probeUrl1 = normalizeProbeUrl(settings.autoSelect.testUrl)
                                val probeUrl2 = settings.autoSelect.secondaryTestUrl
                                    .takeIf { it.isNotBlank() }
                                    ?.let { normalizeProbeUrl(it) }
                                    ?.takeIf { it != probeUrl1 }
                                    ?: "http://www.gstatic.com/generate_204"
                                val updates = coroutineScope {
                                    validChunk.map { node ->
                                        async {
                                            sem.withPermit {
                                                if (cancelScanRequested) return@withPermit null
                                                val r1 = api.testDelay(node.id, probeUrl1, 3200)
                                                val chosen = if (r1.isSuccess) {
                                                    r1
                                                } else if (!cancelScanRequested) {
                                                    api.testDelay(node.id, probeUrl2, 2600)
                                                } else {
                                                    r1
                                                }
                                                chosen.fold(
                                                    onSuccess = { ms ->
                                                        PulseDb.ScanUpdate(node.id, true, ms, computeScore(ms, 0, 0.85f), ts)
                                                    },
                                                    onFailure = {
                                                        PulseDb.ScanUpdate(node.id, false, null, 99999f, ts)
                                                    }
                                                )
                                            }
                                        }
                                    }.awaitAll().filterNotNull()
                                }
                                if (updates.isNotEmpty()) {
                                    alive += updates.count { it.alive }
                                    db.batchUpdateScanResults(updates)
                                }
                            }
                        } finally {
                            activeScannerProc = null
                            runCatching { proc.destroyForcibly() }
                        }
                    }
                }
                tested += chunk.size
                _scanProgress.value = ScanProgress(true, "Проверено $tested/$totalPhase2", tested, totalPhase2, alive)

                // Instant-Connect trigger: connect right away after early batch finds live nodes,
                // while remaining nodes finish scanning seamlessly in the background!
                if (!quickNotified && onQuickReady != null && (alive >= 5 || (idx >= 1 && alive >= 1))) {
                    quickNotified = true
                    runCatching { onQuickReady() }
                }

                // Smart Target stop: once we already have 45+ fast live servers across subscriptions,
                // no need to burn battery probing remaining slow tail nodes!
                if (onlySubId == null && alive >= SMART_TARGET_ALIVE) {
                    onLog("info", "selector", "Набрано $alive живых быстрых серверов — досрочное завершение скана")
                    break
                }
            }

            if (!quickNotified && onQuickReady != null) {
                runCatching { onQuickReady() }
            }

            val phaseText = if (cancelScanRequested) {
                "Остановлено: $alive живых из $tested"
            } else {
                "Готово: $alive живых из $totalAll"
            }
            val done = ScanProgress(false, phaseText, totalPhase2, totalPhase2, alive)
            _scanProgress.value = done
            onLog("info", "selector", "Сканирование завершено: $phaseText")
            done
        }
    }

    suspend fun checkActivePool(
        settings: AppSettings,
        api: ClashApiClient,
        poolIds: List<String>
    ): List<ProxyNode> = withContext(Dispatchers.IO) {
        if (poolIds.isEmpty()) return@withContext emptyList()
        val now = System.currentTimeMillis() / 1000
        val cooldownSecs = settings.autoSelect.cooldownMins * 60L
        val sem = Semaphore(10)

        val url1 = normalizeProbeUrl(settings.autoSelect.testUrl)
        val url2 = settings.autoSelect.secondaryTestUrl.takeIf { it.isNotBlank() }?.let { normalizeProbeUrl(it) }
            ?: "http://www.gstatic.com/generate_204"
        val measured = coroutineScope {
            poolIds.map { id ->
                async {
                    sem.withPermit {
                        val r1 = api.testDelay(id, url1, 4000)
                        val res = if (r1.isSuccess) {
                            val ms1 = r1.getOrThrow()
                            val r2 = api.testDelay(id, url2, 3500)
                            Result.success(r2.fold({ minOf(ms1, it) }, { ms1 }))
                        } else {
                            // Primary failed (e.g. Cloudflare blocked on this node) -> fallback to secondary URL!
                            api.testDelay(id, url2, 4000)
                        }
                        id to res
                    }
                }
            }.awaitAll()
        }

        val updated = mutableListOf<ProxyNode>()
        for ((id, res) in measured) {
            val node = db.getNode(id) ?: continue
            val next = res.fold(
                onSuccess = { ms ->
                    val prevLat = node.latencyMs
                    // If previous latency was inflated by cold-start/legacy HTTPS (>1.6x current), snap cleanly
                    val emaLat = if (prevLat == null || prevLat > (ms * 1.6f).toInt()) {
                        ms
                    } else {
                        (prevLat * 0.35f + ms * 0.65f).toInt()
                    }
                    val jitter = if (prevLat == null || prevLat > (ms * 1.6f).toInt()) 0 else abs(ms - prevLat)
                    val emaJit = ((node.jitterMs ?: jitter) * 0.6f + jitter * 0.4f).toInt()
                    val sr = (node.successRate * 0.75f + 0.25f).coerceIn(0f, 1f)
                    val score = computeScore(emaLat, emaJit, sr)
                    db.updateNodeMetrics(id, true, emaLat, emaJit, sr, score, 0, null, now)
                    node.copy(alive = true, latencyMs = emaLat, jitterMs = emaJit, successRate = sr, score = score, failStreak = 0, cooldownUntil = null, lastTested = now)
                },
                onFailure = {
                    val streak = node.failStreak + 1
                    val sr = (node.successRate * 0.6f).coerceIn(0f, 1f)
                    val cd = if (streak >= settings.autoSelect.failoverThreshold) now + cooldownSecs else node.cooldownUntil
                    db.updateNodeMetrics(id, false, node.latencyMs, node.jitterMs, sr, 99999f, streak, cd, now)
                    node.copy(alive = false, successRate = sr, score = 99999f, failStreak = streak, cooldownUntil = cd, lastTested = now)
                }
            )
            updated.add(next)
        }
        updated.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
    }

    sealed class EvalDecision {
        data object Keep : EvalDecision()
        data class Switch(val node: ProxyNode, val closeConnections: Boolean, val reason: String) : EvalDecision()
        data object PoolExhausted : EvalDecision()
    }

    fun decideSwitch(
        settings: AppSettings,
        activeNode: ProxyNode,
        pool: List<ProxyNode>,
        skippedIds: Set<String> = emptySet(),
        manualChoiceActive: Boolean = false
    ): EvalDecision {
        val refreshedActive = pool.firstOrNull { it.id == activeNode.id } ?: activeNode
        // Prefer healthy backups that the user has NOT manually skipped in this session
        val bestBackup = pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded && it.id !in skippedIds }
            ?: pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded }

        // 1. Always rescue with Failover if active node actually died
        if (!refreshedActive.alive && refreshedActive.failStreak >= settings.autoSelect.failoverThreshold) {
            return if (bestBackup != null) {
                betterStreak.clear()
                EvalDecision.Switch(
                    bestBackup,
                    closeConnections = true,
                    reason = "Failover: ${refreshedActive.name} не отвечает → ${bestBackup.name} (${bestBackup.latencyMs ?: 0} ms)"
                )
            } else {
                EvalDecision.PoolExhausted
            }
        }

        // 2. Respect user's manual selection / "Next node" skips: don't jump back to a skipped node!
        if (!settings.autoSelectEnabled || refreshedActive.pinned || manualChoiceActive) return EvalDecision.Keep

        val nonSkippedBest = pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded && it.id !in skippedIds }
        if (nonSkippedBest != null) {
            val improvement = refreshedActive.score - nonSkippedBest.score
            if (improvement >= settings.autoSelect.hysteresisMs) {
                val c = (betterStreak[nonSkippedBest.id] ?: 0) + 1
                betterStreak[nonSkippedBest.id] = c
                if (c >= settings.autoSelect.hysteresisStreak) {
                    betterStreak.clear()
                    return EvalDecision.Switch(
                        nonSkippedBest,
                        closeConnections = false,
                        reason = "Автовыбор: ${nonSkippedBest.name} стабильно быстрее (+${improvement.toInt()} очков)"
                    )
                }
            } else {
                betterStreak.clear()
            }
        }
        return EvalDecision.Keep
    }

    private fun validateConfig(cfgFile: File): Boolean = runCatching {
        val p = ProcessBuilder(singboxBin.absolutePath, "check", "-c", cfgFile.absolutePath)
            .directory(runtimeDir)
            .redirectErrorStream(true)
            .start()
        p.inputStream.readBytes()
        p.waitFor() == 0
    }.getOrDefault(false)

    private fun filterValidBatch(nodes: List<ProxyNode>, port: Int, secret: String): List<ProxyNode> {
        if (nodes.isEmpty()) return emptyList()
        val f = File(runtimeDir, "scanner_check.json")
        f.writeText(SingBoxConfigGen.generateScannerConfig(nodes, port, secret))
        if (validateConfig(f)) return nodes
        if (nodes.size == 1) return emptyList()
        val mid = nodes.size / 2
        return filterValidBatch(nodes.subList(0, mid), port, secret) +
            filterValidBatch(nodes.subList(mid, nodes.size), port, secret)
    }
}
