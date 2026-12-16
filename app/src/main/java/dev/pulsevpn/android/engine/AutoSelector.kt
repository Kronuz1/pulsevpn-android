package dev.pulsevpn.android.engine

import dev.pulsevpn.android.data.Parsers
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.ScanProgress
import dev.pulsevpn.android.util.SecurityUtils
import dev.pulsevpn.android.util.SecurityUtils.writeTextAtomically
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SwitchEvaluator(
    private val metrics: NodeMetricsStore = NodeMetricsStore()
) {
    private val betterStreak = ConcurrentHashMap<String, Int>()

    fun reset() {
        betterStreak.clear()
    }

    fun decideSwitch(
        settings: AppSettings,
        activeNode: ProxyNode,
        pool: List<ProxyNode>,
        skippedIds: Set<String> = emptySet(),
        manualChoiceActive: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000,
        lastSwitchAtSec: Long = 0L,
        activeUdp: Boolean = false
    ): AutoSelector.EvalDecision {
        val refreshedActive = pool.firstOrNull { it.id == activeNode.id } ?: activeNode
        // Prefer healthy backups that the user has NOT manually skipped in this session
        val bestBackup = pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded && it.id !in skippedIds }
            ?: pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded }

        // 1. Always rescue with Failover if active node actually died (MUST close dead sockets!)
        if (!refreshedActive.alive && refreshedActive.failStreak >= settings.autoSelect.failoverThreshold) {
            return if (bestBackup != null) {
                betterStreak.clear()
                AutoSelector.EvalDecision.Switch(
                    bestBackup,
                    closeConnections = true,
                    reason = "Failover: ${refreshedActive.name} не отвечает → ${bestBackup.name} (${bestBackup.latencyMs ?: 0} ms)"
                )
            } else {
                AutoSelector.EvalDecision.PoolExhausted
            }
        }

        // 2. Respect user's manual selection / pinned node
        if (!settings.autoSelectEnabled || refreshedActive.pinned || manualChoiceActive) {
            return AutoSelector.EvalDecision.Keep
        }

        val nonSkippedBest = pool.firstOrNull { it.id != refreshedActive.id && it.alive && !it.excluded && it.id !in skippedIds }
            ?: return AutoSelector.EvalDecision.Keep

        val activeStats = metrics.getOrFallback(refreshedActive)
        val bestStats = metrics.getOrFallback(nonSkippedBest)
        val upgradeThreshold = settings.autoSelect.hysteresisMs.coerceIn(60, 1000).toFloat()
        val requiredConfirms = settings.autoSelect.hysteresisStreak.coerceIn(1, 5)

        val gain = NodeMetricsStore.computeScore(activeStats) - NodeMetricsStore.computeScore(bestStats)
        val confirmCount = if (gain >= upgradeThreshold) {
            betterStreak.merge(nonSkippedBest.id, 1, Int::plus) ?: 1
        } else {
            betterStreak.clear()
            0
        }

        return when (
            val dec = UpgradePolicy.shouldUpgrade(
                active = activeStats,
                best = bestStats,
                nowSec = nowSec,
                lastSwitchAtSec = lastSwitchAtSec,
                manualChoice = manualChoiceActive,
                activeUdp = activeUdp,
                confirmCount = confirmCount,
                upgradeThreshold = upgradeThreshold,
                requiredConfirms = requiredConfirms
            )
        ) {
            is UpgradeDecision.Switch -> {
                betterStreak.clear()
                AutoSelector.EvalDecision.Switch(
                    node = nonSkippedBest,
                    closeConnections = dec.closeConnections,
                    reason = if (UpgradePolicy.isSeverelyDegraded(activeStats)) {
                        "Деградация ${refreshedActive.name} (p50=${activeStats.p50} ms) → ${nonSkippedBest.name} (p50=${bestStats.p50} ms)"
                    } else {
                        "Автовыбор: ${nonSkippedBest.name} стабильно лучше (+${gain.toInt()} очков, p50=${bestStats.p50} ms)"
                    }
                )
            }
            is UpgradeDecision.Keep, is UpgradeDecision.Defer -> AutoSelector.EvalDecision.Keep
        }
    }
}

class AutoSelector(
    private val db: PulseDb,
    private val singboxBin: File,
    private val runtimeDir: File,
    private val probeRecorder: ProbeRecorder? = null,
    private val onLog: (String, String, String) -> Unit
) {
    private val _scanProgress = MutableStateFlow(ScanProgress())
    val scanProgress: StateFlow<ScanProgress> = _scanProgress

    val metricsStore = NodeMetricsStore()
    private val scanMutex = Mutex()
    private val switchEvaluator = SwitchEvaluator(metricsStore)

    @Volatile private var cancelScanRequested = false
    @Volatile private var activeScannerProc: Process? = null
    private val scanDispatcher = Dispatchers.IO.limitedParallelism(32)
    private val bgScanDispatcher = Dispatchers.IO.limitedParallelism(12)

    fun cancelScan() {
        cancelScanRequested = true
        runCatching { activeScannerProc?.destroyForcibly() }
    }

    fun resetSwitchStreak() {
        switchEvaluator.reset()
    }

    companion object {
        private const val BATCH_SIZE = 160
        private const val CONCURRENT_PROBES = 24
        private const val BG_CONCURRENT_PROBES = 10
        private const val TCP_PREFILTER_CONCURRENCY = 32
        private const val BG_TCP_PREFILTER_CONCURRENCY = 12
        private const val TCP_PREFILTER_TIMEOUT_MS = 1200

        fun computeScore(latencyMs: Int, jitterMs: Int, successRate: Float): Float {
            val loss = (1f - successRate.coerceIn(0f, 1f))
            return latencyMs + jitterMs * 1.5f + loss * 700f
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

        /**
         * Pure selection of a LIVE standby node from current backups (NEVER returns a dead node!).
         */
        fun pickStandby(
            backups: List<ProxyNode>,
            activeId: String?,
            skippedIds: Set<String> = emptySet()
        ): ProxyNode? =
            backups.firstOrNull { it.alive && !it.excluded && it.id != activeId && it.id !in skippedIds }
                ?: backups.firstOrNull { it.alive && !it.excluded && it.id != activeId }

        /**
         * Evaluates whether a sliding window of recent L0 keep-alive outcomes indicates a dead
         * or flapping/zombie active node that needs immediate failover.
         */
        fun shouldTriggerL0Failover(
            consecutiveFails: Int,
            failoverThreshold: Int,
            recentOutcomes: List<Boolean>,
            recentSlowStreak: Int
        ): Boolean {
            if (consecutiveFails >= failoverThreshold.coerceIn(1, 10)) return true
            // Flapping / high packet-loss zombie (e.g., FAIL-OK-FAIL-OK-FAIL = 3/5 failures)
            if (recentOutcomes.size >= 4 && recentOutcomes.count { !it } >= 3) return true
            // Severe persistent lag zombie (3 consecutive probes > 1800ms)
            if (recentSlowStreak >= 3) return true
            return false
        }

        /**
         * Computes a lightweight [0.0..1.5] survivability score per subscription from existing DB metrics
         * and cached service checks (ZERO extra network calls). Prioritizes subscriptions that actually
         * yield fresh working nodes across 20+ messy public subscriptions.
         */
        fun computeSubscriptionHealth(
            nodes: List<ProxyNode>,
            nowSec: Long,
            passingServiceNodeIds: Set<String> = emptySet(),
            zeroServiceNodeIds: Set<String> = emptySet()
        ): Map<String, Float> {
            if (nodes.isEmpty()) return emptyMap()
            val bySub = nodes.groupBy { it.subscriptionId }
            val out = HashMap<String, Float>(bySub.size)
            for ((subId, list) in bySub) {
                val tested = list.count { it.lastTested != null }
                val alive = list.count { it.alive && (it.cooldownUntil == null || it.cooldownUntil <= nowSec) }
                val freshAlive = list.count {
                    it.alive && it.lastTested != null && (nowSec - it.lastTested) <= 30 * 60
                }
                // Smoothed Laplace survival rate so brand-new untested subs stay neutral (~0.25)
                var health = (alive + 0.5f) / (tested + 2.0f)
                if (freshAlive > 0) health += 0.25f
                if (list.any { it.id in passingServiceNodeIds }) health += 0.45f
                if (list.isNotEmpty() && list.all { it.id in zeroServiceNodeIds }) health -= 0.35f
                out[subId] = health.coerceIn(0f, 1.5f)
            }
            return out
        }

        /**
         * Pure instant candidate selection (zero network, <= 5ms) for instant connect.
         */
        fun pickInstantCandidateFromList(
            allNodes: List<ProxyNode>,
            settings: AppSettings,
            lastGoodNodeId: String?,
            nowSec: Long
        ): ProxyNode? {
            val filtered = allNodes.filter {
                settings.selectedNodeId == it.id || !Parsers.isExcludedOrInfoNode(
                    it,
                    settings.autoSelect.excludedKeywords,
                    settings.autoSelect.excludedCountries
                )
            }
            if (filtered.isEmpty()) return null

            val usable = filtered.filter { it.cooldownUntil == null || it.cooldownUntil <= nowSec || it.pinned }
            val c = if (usable.isNotEmpty()) usable else filtered

            settings.selectedNodeId?.let { sel -> c.firstOrNull { it.id == sel } }?.let { return it }
            lastGoodNodeId?.let { id -> c.firstOrNull { it.id == id && it.alive } }?.let { return it }
            c.firstOrNull { it.alive && it.lastTested != null && nowSec - it.lastTested < 30 * 60 }?.let { return it }
            c.firstOrNull { it.alive }?.let { return it }
            c.firstOrNull { it.pinned }?.let { return it }
            return c.firstOrNull()
        }
    }

    /**
     * Stage 3: Instant DB-only node selection (no network, no scan, <= 5ms).
     */
    fun pickInstantCandidate(settings: AppSettings, nowSec: Long = System.currentTimeMillis() / 1000): ProxyNode? {
        val lastGood = db.getAutoState(PulseDb.KEY_LAST_GOOD_NODE)
        val candidates = db.listPoolCandidates(nowSec, settings.selectedNodeId, 200)
        val pool = if (candidates.isNotEmpty()) candidates else db.listNodes(onlyEnabledSubs = true)
        return pickInstantCandidateFromList(pool, settings, lastGood, nowSec)
    }

    /**
     * Stage 1: Full candidate set embedded in config.json selector (default 250 outbounds).
     * Does NOT require fresh metrics (freshness affects ordering, not inclusion), so instant connect
     * works even on an empty/cold metrics DB and hot switches never require restarting sing-box!
     */
    fun buildCandidateSet(settings: AppSettings, activeId: String?): List<ProxyNode> {
        val limit = settings.autoSelect.candidatePoolSize.coerceIn(50, 400)
        val maxPerSub = (limit / 5).coerceAtLeast(10)
        val preferredSet = settings.autoSelect.preferredCountries.map { it.uppercase() }.toSet()
        val nowSec = System.currentTimeMillis() / 1000
        val checkServices = settings.autoSelect.serviceCheckEnabled &&
            ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()

        val all = db.listNodes(onlyEnabledSubs = true).filter {
            it.id == activeId || !Parsers.isExcludedOrInfoNode(
                it,
                settings.autoSelect.excludedKeywords,
                settings.autoSelect.excludedCountries
            )
        }
        val passingIds = if (checkServices) {
            ServiceChecker.getCachedPassingNodeIds(settings.autoSelect.requiredServices, nowSec)
        } else emptySet()
        val zeroIds = if (checkServices) {
            all.filter { ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, nowSec) }
                .mapTo(HashSet()) { it.id }
        } else emptySet()
        val subHealth = computeSubscriptionHealth(all, nowSec, passingIds, zeroIds)

        fun effectiveScore(n: ProxyNode): Float {
            val cc = n.countryCode?.uppercase()
            val prefBonus = if (preferredSet.isNotEmpty() && cc != null && cc in preferredSet) -120f else 0f
            val healthBonus = -(subHealth[n.subscriptionId] ?: 0.25f) * 160f
            val zeroPenalty = if (n.id in zeroIds) 2500f else 0f
            return n.score + prefBonus + healthBonus + zeroPenalty
        }

        val ordered = all.sortedWith(
            compareByDescending<ProxyNode> { it.id == activeId }
                .thenByDescending { it.pinned }
                .thenBy { it.cooldownUntil != null && it.cooldownUntil > nowSec }
                .thenByDescending { it.alive }
                .thenBy { effectiveScore(it) }
        )

        val out = LinkedHashMap<String, ProxyNode>(limit)
        val overflow = mutableListOf<ProxyNode>()
        val perSub = HashMap<String, Int>()
        for (n in ordered) {
            if (out.size >= limit) break
            if (out.containsKey(n.id)) continue
            val cnt = perSub[n.subscriptionId] ?: 0
            if (n.id == activeId || n.pinned || cnt < maxPerSub) {
                perSub[n.subscriptionId] = cnt + 1
                out[n.id] = n
            } else {
                overflow.add(n)
            }
        }
        for (n in overflow) {
            if (out.size >= limit) break
            out.putIfAbsent(n.id, n)
        }
        return out.values.toList()
    }

    fun buildActivePool(settings: AppSettings): List<ProxyNode> {
        val now = System.currentTimeMillis() / 1000
        val poolLimit = settings.autoSelect.poolSize.coerceIn(5, 50)
        val fetchLimit = if (settings.autoSelect.preferredCountries.isNotEmpty()) {
            (poolLimit * 8).coerceAtLeast(200)
        } else {
            (poolLimit * 4).coerceAtLeast(120)
        }
        val all = db.listPoolCandidates(now, settings.selectedNodeId, fetchLimit)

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

    /**
     * Records a single probe outcome (from L0 keep-alive or pool check) through the unified
     * window-metrics store and persists to SQLite.
     */
    fun recordSingleProbe(
        node: ProxyNode,
        ok: Boolean,
        latencyMs: Int?,
        settings: AppSettings,
        probeUrl: String,
        layer: String,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): ProxyNode {
        probeRecorder?.record(node.id, probeUrl, ok, latencyMs, layer)
        val stats = metricsStore.record(node.id, ok, latencyMs)
        val cooldownSecs = settings.autoSelect.cooldownMins * 60L
        val update = buildStatsUpdate(node, stats, ok, latencyMs, settings.autoSelect.failoverThreshold, cooldownSecs, nowSec)
        db.saveNodeStats(update)
        return applyUpdateToNode(node, update)
    }

    private fun buildStatsUpdate(
        node: ProxyNode,
        stats: NodeStats,
        ok: Boolean,
        latencyMs: Int?,
        failoverThreshold: Int,
        cooldownSecs: Long,
        nowSec: Long
    ): PulseDb.NodeStatsUpdate {
        return if (ok && latencyMs != null) {
            val score = NodeMetricsStore.computeScore(stats)
            PulseDb.NodeStatsUpdate(
                nodeId = node.id,
                alive = true,
                latencyMs = stats.p50,
                jitterMs = stats.jitterP90,
                p50Ms = stats.p50,
                p90Ms = stats.p90,
                lossRate = stats.lossRate,
                successRate = stats.successRate,
                score = score,
                failStreak = 0,
                cooldownUntil = null,
                timestamp = nowSec
            )
        } else {
            val streak = node.failStreak + 1
            val cd = if (streak >= failoverThreshold) nowSec + cooldownSecs else node.cooldownUntil
            PulseDb.NodeStatsUpdate(
                nodeId = node.id,
                alive = false,
                latencyMs = node.latencyMs,
                jitterMs = node.jitterMs,
                p50Ms = if (stats.p50 < 9999) stats.p50 else node.p50Ms,
                p90Ms = if (stats.p90 < 9999) stats.p90 else node.p90Ms,
                lossRate = stats.lossRate,
                successRate = stats.successRate,
                score = 99999f,
                failStreak = streak,
                cooldownUntil = cd,
                timestamp = nowSec
            )
        }
    }

    private fun applyUpdateToNode(node: ProxyNode, u: PulseDb.NodeStatsUpdate): ProxyNode = node.copy(
        alive = u.alive,
        latencyMs = u.latencyMs,
        jitterMs = u.jitterMs,
        p50Ms = u.p50Ms,
        p90Ms = u.p90Ms,
        lossRate = u.lossRate,
        successRate = u.successRate,
        score = u.score,
        failStreak = u.failStreak,
        cooldownUntil = u.cooldownUntil,
        lastTested = u.timestamp
    )

    private fun tcpPingMs(host: String, port: Int): Int? = runCatching {
        val start = System.currentTimeMillis()
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), TCP_PREFILTER_TIMEOUT_MS)
            (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
        }
    }.getOrNull()

    suspend fun scanAllNodes(
        settings: AppSettings,
        onlySubId: String? = null,
        backgroundLimit: Int? = null,
        onQuickReady: (suspend () -> Unit)? = null
    ): ScanProgress = withContext(if (backgroundLimit != null) bgScanDispatcher else scanDispatcher) {
        scanMutex.withLock {
            cancelScanRequested = false
            if (!singboxBin.exists()) {
                val p = ScanProgress(false, "libsingbox.so не найден", 0, 0, 0)
                _scanProgress.value = p
                return@withContext p
            }

            val allEligible = db.listNodes(onlyEnabledSubs = onlySubId == null).filter { n ->
                if (onlySubId != null && n.subscriptionId != onlySubId) return@filter false
                !Parsers.isExcludedOrInfoNode(n, settings.autoSelect.excludedKeywords, settings.autoSelect.excludedCountries)
            }
            val targets = if (backgroundLimit != null && allEligible.size > backgroundLimit) {
                // In background mode, sample evenly across subscriptions (preferring alive or least-recently tested)
                val bySub = allEligible
                    .sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.lastTested ?: 0L })
                    .groupBy { it.subscriptionId }
                    .values
                    .map { ArrayDeque(it) }
                val sampled = ArrayList<ProxyNode>(backgroundLimit)
                var added = true
                while (added && sampled.size < backgroundLimit) {
                    added = false
                    for (q in bySub) {
                        if (q.isNotEmpty() && sampled.size < backgroundLimit) {
                            sampled.add(q.removeFirst())
                            added = true
                        }
                    }
                }
                sampled
            } else {
                allEligible
            }
            val totalAll = targets.size
            if (totalAll == 0) {
                val p = ScanProgress(false, "Нет узлов", 0, 0, 0)
                _scanProgress.value = p
                return@withContext p
            }

            val tcpLimit = if (backgroundLimit != null) BG_TCP_PREFILTER_CONCURRENCY else TCP_PREFILTER_CONCURRENCY
            val probeLimit = if (backgroundLimit != null) BG_CONCURRENT_PROBES else CONCURRENT_PROBES
            val now = System.currentTimeMillis() / 1000
            val cooldownSecs = settings.autoSelect.cooldownMins * 60L
            var candidates: List<ProxyNode> = targets

            // Phase 1: Fast TCP Pre-Filter when scanning > 45 nodes
            if (totalAll > 45) {
                val udpNodes = targets.filter { it.protocol == Protocol.HYSTERIA2 || it.protocol == Protocol.TUIC }
                val tcpNodes = targets.filter { it.protocol != Protocol.HYSTERIA2 && it.protocol != Protocol.TUIC }

                _scanProgress.value = ScanProgress(true, "Быстрый TCP-фильтр $totalAll узлов...", 0, totalAll, 0)
                onLog("info", "selector", "Фаза 1: быстрый TCP-фильтр ${tcpNodes.size} узлов (+${udpNodes.size} UDP)")

                val tcpSem = Semaphore(tcpLimit)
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
                        .sortedWith(compareByDescending<Pair<ProxyNode, Int?>> { it.first.alive }.thenBy { it.second!! })
                        .map { it.first }
                    val deadTcp = tcpResults.filter { it.second == null }.map { it.first }

                    if (aliveTcp.isNotEmpty() || udpNodes.isNotEmpty()) {
                        if (deadTcp.isNotEmpty()) {
                            val deadUpdates = deadTcp.map { n ->
                                val st = metricsStore.record(n.id, false, null)
                                buildStatsUpdate(n, st, false, null, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                            }
                            db.batchSaveNodeStats(deadUpdates)
                        }
                        val surviving = aliveTcp + udpNodes
                        val bySub = surviving.groupBy { it.subscriptionId }
                        val orderedQueues = bySub.values
                            .sortedWith(
                                compareByDescending<List<ProxyNode>> { grp -> grp.count { it.alive } }
                                    .thenBy { it.size }
                            )
                            .map { ArrayDeque(it) }

                        val rr = ArrayList<ProxyNode>(surviving.size)
                        var addedAny = true
                        while (addedAny) {
                            addedAny = false
                            for (q in orderedQueues) {
                                if (q.isNotEmpty()) {
                                    rr.add(q.removeFirst())
                                    addedAny = true
                                }
                            }
                        }
                        candidates = rr
                        onLog("info", "selector", "TCP-фильтр отсеял ${deadTcp.size} мёртвых; проверяем все ${candidates.size} выживших по подпискам")
                    }
                }
            }

            if (cancelScanRequested) {
                val p = ScanProgress(false, "Остановлено", 0, totalAll, 0)
                _scanProgress.value = p
                return@withContext p
            }

            // Phase 2: Real sing-box URL-test on surviving candidates
            val totalPhase2 = candidates.size
            _scanProgress.value = ScanProgress(true, "Проверка $totalPhase2 кандидатов...", 0, totalPhase2, 0)
            runtimeDir.mkdirs()

            val scannerPort = settings.clashApiPort + 73
            val secret = SecurityUtils.secureRandomHex(16)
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
                    cfgFile.writeTextAtomically(SingBoxConfigGen.generateScannerConfig(validChunk, scannerPort, secret))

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
                            for (i in 0 until 40) {
                                if (cancelScanRequested || !proc.isAlive) break
                                if (api.isReady()) {
                                    ready = true
                                    break
                                }
                                delay(60)
                            }

                            if (ready && !cancelScanRequested) {
                                val sem = Semaphore(probeLimit)
                                val ts = System.currentTimeMillis() / 1000
                                val probeUrl = normalizeProbeUrl(settings.autoSelect.testUrl)
                                val updates = coroutineScope {
                                    validChunk.map { node ->
                                        async {
                                            sem.withPermit {
                                                if (cancelScanRequested) return@withPermit null
                                                val r = api.testDelay(node.id, probeUrl, 4500)
                                                val ok = r.isSuccess
                                                val ms = r.getOrNull()
                                                probeRecorder?.record(node.id, probeUrl, ok, ms, "L3_scan")
                                                val stats = metricsStore.record(node.id, ok, ms)
                                                buildStatsUpdate(node, stats, ok, ms, settings.autoSelect.failoverThreshold, cooldownSecs, ts)
                                            }
                                        }
                                    }.awaitAll().filterNotNull()
                                }
                                if (updates.isNotEmpty()) {
                                    alive += updates.count { it.alive }
                                    db.batchSaveNodeStats(updates)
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

                if (!quickNotified && onQuickReady != null && (alive >= 3 || (idx >= 1 && alive >= 1))) {
                    quickNotified = true
                    runCatching { onQuickReady() }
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

    /**
     * Probes [targetIds] (or top [poolSize] of [poolIds]) via Clash API using single honest RTT
     * (primary URL; secondary fallback ONLY if primary fails — no min(ms1, ms2) bias!),
     * updates window metrics & DB in a single batch, and returns all [poolIds] sorted by freshness & score.
     */
    suspend fun checkActivePool(
        settings: AppSettings,
        api: ClashApiClient,
        poolIds: List<String>,
        targetIds: List<String>? = null,
        layer: String = "L1_pool"
    ): List<ProxyNode> = withContext(Dispatchers.IO) {
        if (poolIds.isEmpty()) return@withContext emptyList()
        val now = System.currentTimeMillis() / 1000
        val cooldownSecs = settings.autoSelect.cooldownMins * 60L
        val sem = Semaphore(10)

        val existingById = db.getNodesByIds(poolIds).associateBy { it.id }.toMutableMap()
        val probeIds = if (targetIds != null) {
            targetIds.distinct()
        } else {
            // Cap full periodic probe to top poolSize (default 35) out of 250 config candidates
            val cap = settings.autoSelect.poolSize.coerceIn(5, 50)
            existingById.values
                .sortedWith(compareByDescending<ProxyNode> { it.pinned }.thenByDescending { it.alive }.thenBy { it.score })
                .take(cap)
                .map { it.id }
        }

        val url1 = normalizeProbeUrl(settings.autoSelect.testUrl)
        val url2 = settings.autoSelect.secondaryTestUrl.takeIf { it.isNotBlank() }?.let { normalizeProbeUrl(it) }
            ?: "http://www.gstatic.com/generate_204"
        val isInitFast = layer == "L1_init"
        val measured = coroutineScope {
            probeIds.map { id ->
                async {
                    sem.withPermit {
                        if (isInitFast) {
                            Triple(id, url1, api.testDelay(id, url1, 2500))
                        } else {
                            val r1 = api.testDelay(id, url1, 3500)
                            val (usedUrl, res) = if (r1.isSuccess || url1 == url2) {
                                url1 to r1
                            } else {
                                url2 to api.testDelay(id, url2, 3000)
                            }
                            Triple(id, usedUrl, res)
                        }
                    }
                }
            }.awaitAll()
        }

        val batchUpdates = mutableListOf<PulseDb.NodeStatsUpdate>()
        for ((id, usedUrl, res) in measured) {
            val node = existingById[id] ?: db.getNode(id) ?: continue
            val ok = res.isSuccess
            val ms = res.getOrNull()
            probeRecorder?.record(id, usedUrl, ok, ms, layer)
            val stats = metricsStore.record(id, ok, ms)
            val update = buildStatsUpdate(node, stats, ok, ms, settings.autoSelect.failoverThreshold, cooldownSecs, now)
            batchUpdates.add(update)
            existingById[id] = applyUpdateToNode(node, update)
        }
        db.batchSaveNodeStats(batchUpdates)
        existingById.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
    }

    /**
     * Verified parallel failover search inside the already-loaded config.json candidates (up to 250).
     * Probes waves of candidates concurrently via Clash API (wave 1: top 8 backups; wave 2: next 24
     * round-robin across subscriptions; wave 3: next 40) and returns the fastest LIVE node right now,
     * eliminating blind switches to stale/dead standbys!
     */
    suspend fun findVerifiedStandby(
        settings: AppSettings,
        api: ClashApiClient,
        poolIds: List<String>,
        failedActiveId: String,
        preferredBackups: List<ProxyNode>,
        skippedIds: Set<String>,
        hotStandbyId: String? = null
    ): Pair<ProxyNode?, List<ProxyNode>> = withContext(Dispatchers.IO) {
        val allNodes = db.getNodesByIds(poolIds).filter { !it.excluded && it.id != failedActiveId }
        if (allNodes.isEmpty()) return@withContext (null to emptyList())

        val checkServices = settings.autoSelect.serviceCheckEnabled &&
            ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()
        val now = System.currentTimeMillis() / 1000
        val url1 = normalizeProbeUrl(settings.autoSelect.testUrl)
        val cooldownSecs = settings.autoSelect.cooldownMins * 60L
        val zeroServiceIds = if (checkServices) {
            allNodes.filter {
                ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, now)
            }.mapTo(HashSet()) { it.id }
        } else {
            emptySet()
        }
        val passingServiceIds = if (checkServices) {
            ServiceChecker.getCachedPassingNodeIds(settings.autoSelect.requiredServices, now)
        } else {
            emptySet()
        }
        val subHealth = computeSubscriptionHealth(allNodes, now, passingServiceIds, zeroServiceIds)

        val byId = allNodes.associateBy { it.id }
        val updatedMap = byId.toMutableMap()

        // 0) Sub-second Hot-Standby Fast-Path: if our pre-warmed backup has a fresh passing service report
        //    and responds right now (<1.8s), switch immediately without running a 12-node wave scan!
        if (hotStandbyId != null &&
            hotStandbyId != failedActiveId &&
            hotStandbyId in byId &&
            hotStandbyId !in skippedIds &&
            hotStandbyId !in zeroServiceIds
        ) {
            val standbyNode = byId[hotStandbyId]!!
            val hasFreshPassingSvc = !checkServices ||
                ServiceChecker.isCachedPassingServices(hotStandbyId, settings.autoSelect.requiredServices, now)
            if (hasFreshPassingSvc) {
                val quickRes = api.testDelay(hotStandbyId, url1, 1800)
                val ok = quickRes.isSuccess
                val ms = quickRes.getOrNull()
                probeRecorder?.record(hotStandbyId, url1, ok, ms, "L0_hot_standby")
                val stats = metricsStore.record(hotStandbyId, ok, ms)
                val u = buildStatsUpdate(standbyNode, stats, ok, ms, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                db.saveNodeStats(u)
                val nextStandby = applyUpdateToNode(standbyNode, u)
                updatedMap[hotStandbyId] = nextStandby
                if (ok) {
                    val sortedAll = updatedMap.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
                    onLog("info", "selector", "Мгновенный горячий резерв → ${nextStandby.name} (${ms ?: 0} ms)")
                    return@withContext (nextStandby to sortedAll)
                }
            }
        }

        val ordered = LinkedHashSet<String>()

        // 1) Preferred live backups first (non-skipped, non-cooldown, non-0/3 service relays)
        preferredBackups
            .filter {
                it.id != failedActiveId &&
                    !it.excluded &&
                    it.id !in skippedIds &&
                    it.id !in zeroServiceIds &&
                    (it.cooldownUntil == null || it.cooldownUntil <= now) &&
                    it.id in byId
            }
            .forEach { ordered.add(it.id) }

        // 2) Remaining non-cooldown nodes interleaved round-robin across subscriptions,
        //    ordered by live subscription survivability health (working/3-of-3 subs first!)
        val bySub = allNodes
            .filter { it.id !in zeroServiceIds && (it.cooldownUntil == null || it.cooldownUntil <= now) }
            .sortedWith(
                compareByDescending<ProxyNode> { it.id in passingServiceIds }
                    .thenByDescending { it.alive }
                    .thenBy { it.score }
            )
            .groupBy { it.subscriptionId }
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<String, List<ProxyNode>>> { subHealth[it.key] ?: 0f }
                    .thenBy { entry -> entry.value.minOfOrNull { it.score } ?: Float.MAX_VALUE }
            )
            .map { ArrayDeque(it.value) }
        var added = true
        while (added) {
            added = false
            for (q in bySub) {
                if (q.isNotEmpty()) {
                    val n = q.removeFirst()
                    if (n.id !in skippedIds) ordered.add(n.id)
                    added = true
                }
            }
        }
        // 3) Cooldown & skipped nodes as fallback, and known 0/3 service nodes as absolute last resort
        allNodes.filter { it.id !in zeroServiceIds && it.id !in ordered && it.id !in skippedIds }.forEach { ordered.add(it.id) }
        allNodes.filter { it.id in skippedIds && it.id !in zeroServiceIds }.forEach { ordered.add(it.id) }
        allNodes.filter { it.id in zeroServiceIds }.forEach { ordered.add(it.id) }

        val candidateQueue = ordered.toList()
        val waves = listOf(0 until 12, 12 until 36, 36 until 68)
        val startedAtMs = System.currentTimeMillis()

        var bestPartialWinner: Pair<ProxyNode, dev.pulsevpn.android.model.NodeServiceReport>? = null

        for (wave in waves) {
            // Hard 15-second total failover budget so UI/tunnel never stalls for 45+ seconds
            // while still allowing Wave 2/3 when Wave 1 hits only 0/3 relays
            if (System.currentTimeMillis() - startedAtMs >= 15_000L) break
            val slice = candidateQueue.subList(wave.first.coerceAtMost(candidateQueue.size), (wave.last + 1).coerceAtMost(candidateQueue.size))
            if (slice.isEmpty()) break

            // Single-URL high-concurrency wave probe (2200ms) -> 3x faster than double-URL 4.2s per dead node!
            // Live winners are immediately verified against real services (YouTube/Telegram/TikTok) right below.
            val sem = Semaphore(20)
            val measured = coroutineScope {
                slice.map { id ->
                    async {
                        sem.withPermit {
                            Triple(id, url1, api.testDelay(id, url1, 2200))
                        }
                    }
                }.awaitAll()
            }

            val batchUpdates = mutableListOf<PulseDb.NodeStatsUpdate>()
            val liveWave = mutableListOf<ProxyNode>()
            for ((id, usedUrl, res) in measured) {
                val node = updatedMap[id] ?: continue
                val ok = res.isSuccess
                val ms = res.getOrNull()
                probeRecorder?.record(id, usedUrl, ok, ms, "L0_verified_failover")
                val stats = metricsStore.record(id, ok, ms)
                val u = buildStatsUpdate(node, stats, ok, ms, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                batchUpdates.add(u)
                val next = applyUpdateToNode(node, u)
                updatedMap[id] = next
                if (ok) liveWave.add(next)
            }
            db.batchSaveNodeStats(batchUpdates)

            if (liveWave.isNotEmpty()) {
                val sortedAll = updatedMap.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
                if (!checkServices) {
                    val winner = liveWave.minByOrNull { it.latencyMs ?: Int.MAX_VALUE }
                    return@withContext (winner to sortedAll)
                }

                // Verify top 5 fastest live candidates in this wave against required services (pushing cached 0/3 last)
                val topCandidates = liveWave
                    .sortedWith(
                        compareBy<ProxyNode> {
                            if (ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, now)) 1 else 0
                        }.thenBy { it.latencyMs ?: Int.MAX_VALUE }
                    )
                    .take(5)
                val reports = coroutineScope {
                    topCandidates.map { cand ->
                        async {
                            cand to ServiceChecker.checkNodeViaClashApi(
                                api = api,
                                nodeId = cand.id,
                                serviceIds = settings.autoSelect.requiredServices
                            )
                        }
                    }.awaitAll()
                }
                val bestReport = ServiceChecker.pickBestByServiceReports(reports.map { it.second })
                val bestPair = reports.firstOrNull { it.first.id == bestReport?.nodeId }
                if (bestPair != null) {
                    if (bestPair.second.allOk) {
                        val labels = bestPair.second.results.joinToString("/") { it.label }
                        onLog("info", "selector", "Сервисы ОК ($labels) на ${bestPair.first.name} (${bestPair.second.avgLatencyMs ?: bestPair.first.latencyMs ?: 0} ms)")
                        return@withContext (bestPair.first to sortedAll)
                    }
                    // If a candidate passed >= 2 services (or majority), use it immediately rather than stalling 15s on more waves!
                    val majorityOk = bestPair.second.passedCount * 2 >= bestPair.second.results.size && bestPair.second.passedCount > 0
                    val curBest = bestPartialWinner
                    val candBetter = curBest == null ||
                        bestPair.second.passedCount > curBest.second.passedCount ||
                        (bestPair.second.passedCount == curBest.second.passedCount &&
                            (bestPair.first.latencyMs ?: Int.MAX_VALUE) < (curBest.first.latencyMs ?: Int.MAX_VALUE))
                    if (candBetter) {
                        bestPartialWinner = bestPair
                    }
                    if (majorityOk) {
                        onLog("info", "selector", "Выбрана живая нода ${bestPair.first.name} (${bestPair.second.passedCount}/${bestPair.second.results.size} сервисов)")
                        return@withContext (bestPair.first to sortedAll)
                    }
                }
            }
        }

        val sortedAll = updatedMap.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
        if (bestPartialWinner != null) {
            val (n, rep) = bestPartialWinner!!
            if (rep.passedCount > 0) {
                onLog("warn", "selector", "Частичное совпадение сервисов (${rep.passedCount}/${rep.results.size}) на ${n.name}")
            } else {
                onLog("warn", "selector", "Живая нода без ответа сервисов (0/${rep.results.size}) на ${n.name}")
            }
            return@withContext (n to sortedAll)
        }
        null to sortedAll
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
        manualChoiceActive: Boolean = false,
        nowSec: Long = System.currentTimeMillis() / 1000,
        lastSwitchAtSec: Long = 0L,
        activeUdp: Boolean = false
    ): EvalDecision = switchEvaluator.decideSwitch(
        settings = settings,
        activeNode = activeNode,
        pool = pool,
        skippedIds = skippedIds,
        manualChoiceActive = manualChoiceActive,
        nowSec = nowSec,
        lastSwitchAtSec = lastSwitchAtSec,
        activeUdp = activeUdp
    )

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
        f.writeTextAtomically(SingBoxConfigGen.generateScannerConfig(nodes, port, secret))
        if (validateConfig(f)) return nodes
        if (nodes.size == 1) return emptyList()
        val mid = nodes.size / 2
        return filterValidBatch(nodes.subList(0, mid), port, secret) +
            filterValidBatch(nodes.subList(mid, nodes.size), port, secret)
    }
}
