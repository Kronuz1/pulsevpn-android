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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private val scanDispatcher = Dispatchers.IO.limitedParallelism(48)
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
        private const val WAVE_SIZE = 400
        private const val CONCURRENT_PROBES = 32
        private const val BG_CONCURRENT_PROBES = 12
        private const val TCP_PREFILTER_CONCURRENCY = 48
        private const val BG_TCP_PREFILTER_CONCURRENCY = 16
        private const val TCP_PREFILTER_TIMEOUT_MS = 900

        fun computeScore(latencyMs: Int, jitterMs: Int, successRate: Float): Float {
            val loss = (1f - successRate.coerceIn(0f, 1f))
            return latencyMs + jitterMs * 1.5f + loss * 700f
        }

        /**
         * Upgrades legacy connectivity-only URLs (`cp.cloudflare.com` / `gstatic.com`, which falsely
         * pass on Russian bank relays and DPI-broken servers) to real Telegram reachability (`https://api.telegram.org/`).
         */
        fun normalizeProbeUrl(url: String): String = when (url.trim().lowercase()) {
            "",
            "http://cp.cloudflare.com/generate_204",
            "https://cp.cloudflare.com/generate_204",
            "http://www.gstatic.com/generate_204",
            "https://www.gstatic.com/generate_204" -> "https://api.telegram.org/"
            else -> url.trim()
        }

        fun normalizeSecondaryProbeUrl(url: String): String = when (url.trim().lowercase()) {
            "",
            "http://cp.cloudflare.com/generate_204",
            "https://cp.cloudflare.com/generate_204",
            "http://www.gstatic.com/generate_204",
            "https://www.gstatic.com/generate_204" -> "https://www.youtube.com/generate_204"
            else -> url.trim()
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
                settings.selectedNodeId == it.id || (
                    !Parsers.isExcludedOrInfoNode(
                        it,
                        settings.autoSelect.excludedKeywords,
                        settings.autoSelect.excludedCountries
                    ) && !Parsers.isNonBypassAutoNode(it, settings.autoSelect.preferredCountries)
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
            it.id == activeId || (
                !Parsers.isExcludedOrInfoNode(
                    it,
                    settings.autoSelect.excludedKeywords,
                    settings.autoSelect.excludedCountries
                ) && !Parsers.isNonBypassAutoNode(it, settings.autoSelect.preferredCountries)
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
        stopAfterAlive: Int? = null,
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
                !Parsers.isExcludedOrInfoNode(n, settings.autoSelect.excludedKeywords, settings.autoSelect.excludedCountries) &&
                    !Parsers.isNonBypassAutoNode(n, settings.autoSelect.preferredCountries)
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
                // Interleave ALL 2000-3000 nodes round-robin across all subscriptions so early batches cover every sub!
                val bySub = allEligible
                    .sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.lastTested ?: 0L })
                    .groupBy { it.subscriptionId }
                    .values
                    .map { ArrayDeque(it) }
                val rrAll = ArrayList<ProxyNode>(allEligible.size)
                var added = true
                while (added) {
                    added = false
                    for (q in bySub) {
                        if (q.isNotEmpty()) {
                            rrAll.add(q.removeFirst())
                            added = true
                        }
                    }
                }
                rrAll
            }
            val totalAll = targets.size
            if (totalAll == 0) {
                val p = ScanProgress(false, "Нет узлов", 0, 0, 0)
                _scanProgress.value = p
                return@withContext p
            }

            val tcpLimit = if (backgroundLimit != null) BG_TCP_PREFILTER_CONCURRENCY else TCP_PREFILTER_CONCURRENCY
            val probeLimit = if (backgroundLimit != null) BG_CONCURRENT_PROBES else CONCURRENT_PROBES
            val cooldownSecs = settings.autoSelect.cooldownMins * 60L
            runtimeDir.mkdirs()

            val scannerPort = settings.clashApiPort + 73
            val secret = SecurityUtils.secureRandomHex(16)
            val probeUrl = normalizeProbeUrl(settings.autoSelect.testUrl)
            var processedTotal = 0
            var testedPhase2 = 0
            var alive = 0
            var quickNotified = false
            var stoppedEarly = false

            // When stopAfterAlive is set (e.g. startup warm-up looking for 25 live Telegram nodes across 2000-3000 servers),
            // sweep round-robin across ALL subscriptions in 400-node waves: fast TCP pre-filter + sing-box Telegram test per wave,
            // stopping immediately once stopAfterAlive is reached (or sweeping all 3000 if needed!).
            val waves: List<List<ProxyNode>> = if (stopAfterAlive != null && totalAll > WAVE_SIZE) {
                targets.chunked(WAVE_SIZE)
            } else {
                listOf(targets)
            }

            for ((waveIdx, waveTargets) in waves.withIndex()) {
                if (cancelScanRequested || stoppedEarly) break
                val now = System.currentTimeMillis() / 1000
                var candidates: List<ProxyNode> = waveTargets
                val wavePrefix = if (waves.size > 1) "Волна ${waveIdx + 1}/${waves.size}: " else ""

                // Phase 1: Fast TCP Pre-Filter when wave has > 45 nodes
                if (waveTargets.size > 45) {
                    val udpNodes = waveTargets.filter { it.protocol == Protocol.HYSTERIA2 || it.protocol == Protocol.TUIC }
                    val tcpNodes = waveTargets.filter { it.protocol != Protocol.HYSTERIA2 && it.protocol != Protocol.TUIC }

                    _scanProgress.value = ScanProgress(
                        true,
                        "${wavePrefix}TCP-фильтр ${waveTargets.size} из $totalAll...",
                        processedTotal,
                        totalAll,
                        alive
                    )
                    onLog("info", "selector", "${wavePrefix}быстрый TCP-фильтр ${tcpNodes.size} узлов (+${udpNodes.size} UDP)")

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
                                    if (done % 50 == 0 || done == tcpNodes.size) {
                                        _scanProgress.value = ScanProgress(
                                            true,
                                            "${wavePrefix}TCP $done/${tcpNodes.size} (${tcpAlive.get()} откл.)",
                                            processedTotal,
                                            totalAll,
                                            alive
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
                                processedTotal += deadTcp.size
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
                            onLog("info", "selector", "${wavePrefix}TCP отсеял ${deadTcp.size} мёртвых; тестируем ${candidates.size} через Telegram")
                        } else {
                            // All TCP nodes in this wave were unreachable
                            val deadUpdates = deadTcp.map { n ->
                                val st = metricsStore.record(n.id, false, null)
                                buildStatsUpdate(n, st, false, null, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                            }
                            if (deadUpdates.isNotEmpty()) db.batchSaveNodeStats(deadUpdates)
                            processedTotal += waveTargets.size
                            continue
                        }
                    }
                }

                if (cancelScanRequested) break

                // Phase 2: Real sing-box Telegram URL-test on surviving candidates in this wave
                val chunks = candidates.chunked(BATCH_SIZE)
                for ((idx, chunk) in chunks.withIndex()) {
                    if (cancelScanRequested) break
                    _scanProgress.value = ScanProgress(
                        true,
                        "${wavePrefix}проверка $processedTotal/$totalAll (живых: $alive)",
                        processedTotal,
                        totalAll,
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
                                    val updates = coroutineScope {
                                        validChunk.map { node ->
                                            async {
                                                sem.withPermit {
                                                    if (cancelScanRequested) return@withPermit null
                                                    val r = api.testDelay(node.id, probeUrl, 3800)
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
                    testedPhase2 += chunk.size
                    processedTotal += chunk.size
                    _scanProgress.value = ScanProgress(true, "Проверено $processedTotal/$totalAll (живых: $alive)", processedTotal, totalAll, alive)

                    if (!quickNotified && onQuickReady != null && (alive >= 3 || (waveIdx == 0 && idx >= 1 && alive >= 1))) {
                        quickNotified = true
                        runCatching { onQuickReady() }
                    }
                    if (stopAfterAlive != null && alive >= stopAfterAlive) {
                        stoppedEarly = true
                        onLog("info", "selector", "Найдено $alive живых Telegram-узлов — прогрев завершён досрочно (просмотрено $processedTotal из $totalAll)")
                        break
                    }
                }
            }

            if (!quickNotified && onQuickReady != null) {
                runCatching { onQuickReady() }
            }

            val phaseText = when {
                cancelScanRequested -> "Остановлено: $alive живых из $processedTotal"
                stoppedEarly -> "Найдено $alive живых (просмотрено $processedTotal из $totalAll)"
                else -> "Готово: $alive живых из $totalAll"
            }
            val done = ScanProgress(false, phaseText, processedTotal.coerceAtMost(totalAll), totalAll, alive)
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
        val url2 = normalizeSecondaryProbeUrl(settings.autoSelect.secondaryTestUrl)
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
     * Sub-second Race-to-First-Winner failover inside the loaded config.json candidates (up to 400):
     * Races batches of 30 -> 60 -> 100 nodes in parallel against `https://api.telegram.org/` using a
     * Channel and returns IMMEDIATELY the millisecond the first live node responds (+180ms grace to
     * grab an even faster concurrent winner) — cancelling all remaining probes in flight!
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
        val now = System.currentTimeMillis() / 1000
        val allNodes = db.getNodesByIds(poolIds).filter {
            !it.excluded &&
                it.id != failedActiveId &&
                !Parsers.isNonBypassAutoNode(it, settings.autoSelect.preferredCountries)
        }
        if (allNodes.isEmpty()) return@withContext (null to emptyList())

        val url1 = normalizeProbeUrl(settings.autoSelect.testUrl)
        val cooldownSecs = settings.autoSelect.cooldownMins * 60L
        val zeroServiceIds = allNodes.filter {
            ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, now)
        }.mapTo(HashSet()) { it.id }
        val passingServiceIds = ServiceChecker.getCachedPassingNodeIds(settings.autoSelect.requiredServices, now)
        val subHealth = computeSubscriptionHealth(allNodes, now, passingServiceIds, zeroServiceIds)

        val byId = allNodes.associateBy { it.id }
        val updatedMap = byId.toMutableMap()

        val ordered = LinkedHashSet<String>()

        // 1) Hot standby & ALL currently alive non-cooldown non-0/N nodes FIRST (so warm-up winners race immediately!)
        if (hotStandbyId != null && hotStandbyId in byId && hotStandbyId !in skippedIds && hotStandbyId !in zeroServiceIds) {
            ordered.add(hotStandbyId)
        }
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

        allNodes
            .filter {
                it.alive &&
                    it.id !in skippedIds &&
                    it.id !in zeroServiceIds &&
                    (it.cooldownUntil == null || it.cooldownUntil <= now)
            }
            .sortedBy { it.score }
            .forEach { ordered.add(it.id) }

        // 2) Remaining non-cooldown nodes interleaved round-robin across subscriptions by survival health
        val bySub = allNodes
            .filter { it.id !in ordered && it.id !in zeroServiceIds && (it.cooldownUntil == null || it.cooldownUntil <= now) }
            .sortedWith(
                compareByDescending<ProxyNode> { it.id in passingServiceIds }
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
        // 3) Cooldown & skipped nodes as fallback
        allNodes.filter { it.id !in zeroServiceIds && it.id !in ordered && it.id !in skippedIds }.forEach { ordered.add(it.id) }
        allNodes.filter { it.id in skippedIds && it.id !in zeroServiceIds && it.id !in ordered }.forEach { ordered.add(it.id) }

        val candidateQueue = ordered.toList()
        val batches = listOf(0 until 30, 30 until 90, 90 until 190)

        for (batch in batches) {
            if (batch.first >= candidateQueue.size) break
            val slice = candidateQueue.subList(batch.first, (batch.last + 1).coerceAtMost(candidateQueue.size))
            if (slice.isEmpty()) break

            val winnerChannel = Channel<Pair<String, Int>>(Channel.UNLIMITED)
            val failedIds = java.util.Collections.synchronizedList(mutableListOf<String>())
            val sem = Semaphore(30)
            val batchJob = SupervisorJob()
            val batchScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + batchJob)

            for (id in slice) {
                batchScope.launch {
                    sem.withPermit {
                        val res = api.testDelay(id, url1, 2_800)
                        val ms = res.getOrNull()
                        if (ms != null) {
                            winnerChannel.trySend(id to ms)
                        } else {
                            failedIds.add(id)
                        }
                    }
                }
            }

            // Wait up to 3.0s for the VERY FIRST winner, then collect any faster concurrent arrivals for 180ms!
            val firstWin = withTimeoutOrNull(3_000L) { winnerChannel.receive() }
            val winners = mutableListOf<Pair<String, Int>>()
            if (firstWin != null) {
                winners.add(firstWin)
                val graceDeadline = System.currentTimeMillis() + 180L
                while (true) {
                    val rem = graceDeadline - System.currentTimeMillis()
                    if (rem <= 0L) break
                    val more = withTimeoutOrNull(rem) { winnerChannel.receive() } ?: break
                    winners.add(more)
                }
            }
            // Cancel all remaining slow/dead probes in this batch immediately!
            batchScope.cancel()
            winnerChannel.close()

            val batchUpdates = mutableListOf<PulseDb.NodeStatsUpdate>()
            for ((id, ms) in winners) {
                val node = updatedMap[id] ?: continue
                probeRecorder?.record(id, url1, true, ms, "L0_race_failover")
                val stats = metricsStore.record(id, true, ms)
                val u = buildStatsUpdate(node, stats, true, ms, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                batchUpdates.add(u)
                updatedMap[id] = applyUpdateToNode(node, u)
            }
            val failedSnap = synchronized(failedIds) { failedIds.toList() }
            for (id in failedSnap) {
                val node = updatedMap[id] ?: continue
                probeRecorder?.record(id, url1, false, null, "L0_race_failover")
                val stats = metricsStore.record(id, false, null)
                val u = buildStatsUpdate(node, stats, false, null, settings.autoSelect.failoverThreshold, cooldownSecs, now)
                batchUpdates.add(u)
                updatedMap[id] = applyUpdateToNode(node, u)
            }
            if (batchUpdates.isNotEmpty()) {
                db.batchSaveNodeStats(batchUpdates)
            }

            val bestWin = winners.minByOrNull { it.second }
            if (bestWin != null) {
                val winnerNode = updatedMap[bestWin.first]
                val sortedAll = updatedMap.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
                if (winnerNode != null) {
                    onLog("info", "selector", "Telegram ОК на ${winnerNode.name} (${bestWin.second} ms)")
                    return@withContext (winnerNode to sortedAll)
                }
            }
        }

        val sortedAll = updatedMap.values.sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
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
