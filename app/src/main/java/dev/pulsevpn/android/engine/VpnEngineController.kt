package dev.pulsevpn.android.engine

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.data.RoutingPresets
import dev.pulsevpn.android.data.SubscriptionFetcher
import dev.pulsevpn.android.model.AndroidProfileBundle
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.ConnectError
import dev.pulsevpn.android.model.ConnectionState
import dev.pulsevpn.android.model.EngineStatus
import dev.pulsevpn.android.model.ExportedSub
import dev.pulsevpn.android.model.LiveConnection
import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.model.LogEntry
import dev.pulsevpn.android.model.MultiIpCheckResult
import dev.pulsevpn.android.model.NodeServiceReport
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.service.PulseTileService
import dev.pulsevpn.android.service.PulseVpnService
import dev.pulsevpn.android.util.SecurityUtils
import dev.pulsevpn.android.util.SecurityUtils.writeTextAtomically
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.ArrayDeque

enum class TrafficErrorSignal { NONE, WAKE_L0, FAILOVER_EOF_BURST }

/**
 * Watches real sing-box outbound traffic errors for the currently active node:
 * - Wakes up L0 keep-alive immediately on timeout/EOF bursts (>= 5 errors in 15s) instead of waiting 6-15s.
 * - Triggers direct verified failover on severe EOF/reset storms (>= 8 EOFs in 15s) from overloaded free
 *   servers that still pass lightweight cp.cloudflare.com pings while killing real TLS app sockets.
 */
class ActiveErrorBurstDetector(
    private val windowMs: Long = 15_000L,
    private val wakeThreshold: Int = 5,
    private val eofFailoverThreshold: Int = 8,
    private val timeoutFailoverThreshold: Int = 10,
    private val wakeCooldownMs: Long = 4_000L,
    private val failoverCooldownMs: Long = 25_000L
) {
    private var trackedNodeId: String? = null
    private val allErrors = ArrayDeque<Long>()
    private val eofErrors = ArrayDeque<Long>()
    private var lastWakeAtMs: Long = 0L
    private var lastFailoverAtMs: Long = 0L

    @Synchronized
    fun reset(nodeId: String? = null) {
        trackedNodeId = nodeId
        allErrors.clear()
        eofErrors.clear()
    }

    @Synchronized
    fun onSingBoxLine(line: String, activeNodeId: String, nowMs: Long): TrafficErrorSignal {
        if (!line.contains("using outbound/")) return TrafficErrorSignal.NONE
        if (!line.contains("[$activeNodeId]")) return TrafficErrorSignal.NONE
        // Ignore normal socket teardown during switch / app cancellation
        if (line.contains("use of closed network connection") || line.contains("context canceled")) {
            return TrafficErrorSignal.NONE
        }
        val isEof = line.contains(": EOF") ||
            line.contains("connection reset by peer") ||
            line.contains("broken pipe")
        val isTimeout = line.contains("context deadline exceeded") ||
            line.contains("i/o timeout")
        if (!isEof && !isTimeout) return TrafficErrorSignal.NONE

        if (trackedNodeId != activeNodeId) {
            trackedNodeId = activeNodeId
            allErrors.clear()
            eofErrors.clear()
        }
        val cutoff = nowMs - windowMs
        while (allErrors.isNotEmpty() && (allErrors.peekFirst() ?: Long.MAX_VALUE) < cutoff) allErrors.removeFirst()
        while (eofErrors.isNotEmpty() && (eofErrors.peekFirst() ?: Long.MAX_VALUE) < cutoff) eofErrors.removeFirst()

        allErrors.addLast(nowMs)
        if (isEof) eofErrors.addLast(nowMs)

        if ((eofErrors.size >= eofFailoverThreshold || allErrors.size >= timeoutFailoverThreshold) &&
            nowMs - lastFailoverAtMs >= failoverCooldownMs
        ) {
            lastFailoverAtMs = nowMs
            allErrors.clear()
            eofErrors.clear()
            return TrafficErrorSignal.FAILOVER_EOF_BURST
        }
        if (allErrors.size >= wakeThreshold && nowMs - lastWakeAtMs >= wakeCooldownMs) {
            lastWakeAtMs = nowMs
            return TrafficErrorSignal.WAKE_L0
        }
        return TrafficErrorSignal.NONE
    }
}

class VpnEngineController(
    private val context: Context,
    val db: PulseDb,
    val fetcher: SubscriptionFetcher
) {
    companion object {
        const val CURRENT_PROFILE_SCHEMA_VERSION = 1
        private const val FULL_POOL_CHECK_INTERVAL_SEC = 300L
        private const val CONNECTING_TIMEOUT_MS = 20_000L
        private const val L0_SCREEN_ON_INTERVAL_MS = 6_000L
        private const val L0_SCREEN_OFF_INTERVAL_MS = 15_000L
        private const val L0_FAST_RETRY_DELAY_MS = 2_500L
        private const val L0_POST_SWITCH_GRACE_SEC = 9L
        private const val L0_PROBE_TIMEOUT_MS = 3_500
        private const val L0_SLOW_LATENCY_MS = 1_800
        private const val STANDBY_WARM_INTERVAL_SEC = 150L
        private const val POOL_RELOAD_COOLDOWN_SEC = 180L
        private const val EOF_NODE_COOLDOWN_SEC = 20 * 60L
        private const val ZERO_SERVICE_COOLDOWN_SEC = 15 * 60L
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val singboxBin: File = File(context.applicationInfo.nativeLibraryDir, "libsingbox.so")
    val runtimeDir: File = File(context.filesDir, "runtime").apply { mkdirs() }
    val rulesetsDir: File = File(context.filesDir, "rulesets").apply { mkdirs() }
    val logsDir: File = File(context.filesDir, "logs").apply { mkdirs() }

    val fileLogger = RollingFileLogger(logsDir)
    val probeRecorder = ProbeRecorder(logsDir)

    private val logsBuffer = ArrayDeque<LogEntry>(550)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status

    private val _multiIpCheck = MutableStateFlow<MultiIpCheckResult?>(null)
    val multiIpCheck: StateFlow<MultiIpCheckResult?> = _multiIpCheck

    private val _serviceReport = MutableStateFlow<NodeServiceReport?>(null)
    val serviceReport: StateFlow<NodeServiceReport?> = _serviceReport

    private val _lastConfigJson = MutableStateFlow("")
    val lastConfigJson: StateFlow<String> = _lastConfigJson

    private val _speedHistory = MutableStateFlow<List<Long>>(emptyList())
    val speedHistory: StateFlow<List<Long>> = _speedHistory

    private val connectMutex = Mutex()
    private val switchMutex = Mutex()
    private val failoverMutex = Mutex()
    private val skippedNodeIds = LinkedHashSet<String>()
    private val l0WakeupChannel = Channel<Unit>(Channel.CONFLATED)
    private val trafficErrorDetector = ActiveErrorBurstDetector()
    @Volatile private var manualChoiceActive: Boolean = false

    val selector = AutoSelector(db, singboxBin, runtimeDir, probeRecorder) { level, src, msg ->
        pushLog(level, src, msg)
    }

    @Volatile var activePoolIds: List<String> = emptyList()
    @Volatile var clashApi: ClashApiClient? = null
    @Volatile var isScreenOn: Boolean = true

    private var monitorJob: Job? = null
    private var keepAliveJob: Job? = null
    private var connectingTimeoutJob: Job? = null
    private var ipCheckJob: Job? = null
    private var serviceCheckJob: Job? = null
    private var housekeepingJob: Job? = null
    private var bgMaintenanceJob: Job? = null
    @Volatile private var lastBgScanAtSec: Long = 0L
    @Volatile private var lastBgSubRefreshAtSec: Long = 0L
    @Volatile private var lastFullPoolCheckSec: Long = 0L
    @Volatile private var lastSwitchAtSec: Long = 0L
    @Volatile private var lastPoolReloadAtSec: Long = 0L
    @Volatile private var hotStandbyNodeId: String? = null
    private val jsonCodec = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun pushLog(level: String, source: String, message: String) {
        val trimmed = SecurityUtils.redactText(message.trim())
        if (trimmed.isEmpty()) return
        val nowSec = System.currentTimeMillis() / 1000
        synchronized(logsBuffer) {
            if (logsBuffer.size >= 500) logsBuffer.removeFirst()
            logsBuffer.addLast(LogEntry(nowSec, level, source, trimmed))
            _logs.value = logsBuffer.toList().reversed()
        }
        fileLogger.append(nowSec, level, source, trimmed)
    }

    fun clearLogs() {
        synchronized(logsBuffer) {
            logsBuffer.clear()
            _logs.value = emptyList()
        }
    }

    fun isConnected(): Boolean =
        _status.value.state == ConnectionState.CONNECTED || _status.value.state == ConnectionState.RECONNECTING

    fun currentLocalProxy(settings: AppSettings = db.loadSettings()): LocalProxyConfig? =
        if (isConnected()) LocalProxyConfig(port = settings.mixedPort, password = settings.localProxyPassword) else null

    fun warmUpOnStart() {
        scope.launch {
            delay(1500)
            val settings = db.loadSettings()
            if (!settings.autoSelectEnabled || isConnected()) return@launch
            val total = db.countEnabledNodes()
            if (total == 0) return@launch
            val now = System.currentTimeMillis() / 1000
            val freshAlive = db.countFreshAliveNodes(now - 30 * 60)
            if (freshAlive < 5) {
                pushLog("info", "selector", "Фоновый прогрев пула при запуске...")
                selector.scanAllNodes(settings, backgroundLimit = 200)
            }
        }
    }

    /**
     * Instant Zero-Network Connect (Stage 1 + Stage 3):
     * 1. Checks Android VPN consent & core binary.
     * 2. Picks first node purely from local SQLite (<= 5ms, ZERO network requests before TUN!).
     * 3. Embeds up to 250 candidates into config.json so all future switches are 8ms hot-switches
     *    without restarting sing-box or dropping TUN.
     * 4. Launches PulseVpnService immediately.
     * 5. Refreshes stale subscriptions, downloads missing .srs, and warms cold metrics in background.
     *
     * INVARIANT: Background loops NEVER call connectAutopilot(). Changing active node happens
     * strictly via hotSwitchNode(); config.json rebuild happens only on explicit user action or connect.
     */
    suspend fun connectAutopilot(requestedNodeId: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            connectAutopilotLocked(requestedNodeId)
        }
    }

    private suspend fun connectAutopilotLocked(requestedNodeId: String?): Result<Unit> {
        if (VpnService.prepare(context) != null) {
            return Result.failure(ConnectError.NeedsPermission)
        }
        if (!singboxBin.exists()) {
            val err = ConnectError.CoreMissing(singboxBin.absolutePath)
            setError(err.message)
            return Result.failure(err)
        }

        // Stop any prior background warm-up scan so startup failover has 100% network & IO priority
        housekeepingJob?.cancel()
        housekeepingJob = null
        bgMaintenanceJob?.cancel()
        bgMaintenanceJob = null
        if (selector.scanProgress.value.running) {
            selector.cancelScan()
        }

        var settings = db.loadSettings()
        if (requestedNodeId != null) {
            settings = settings.copy(selectedNodeId = requestedNodeId)
            db.saveSettings(settings)
            manualChoiceActive = true
            synchronized(skippedNodeIds) { skippedNodeIds.remove(requestedNodeId) }
        } else {
            manualChoiceActive = false
            synchronized(skippedNodeIds) { skippedNodeIds.clear() }
        }

        val nowSec = System.currentTimeMillis() / 1000
        val initialNode = if (requestedNodeId != null) {
            db.getNode(requestedNodeId) ?: selector.pickInstantCandidate(settings, nowSec)
        } else {
            selector.pickInstantCandidate(settings, nowSec)
        }
        if (initialNode == null) {
            _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
            return Result.failure(ConnectError.NoNodes)
        }

        val candidates = selector.buildCandidateSet(settings, initialNode.id)
            .distinctBy { it.id }
            .filter {
                runCatching {
                    SingBoxConfigGen.sanitizeAndValidateOutbound(org.json.JSONObject(it.singboxOutboundJson)) != null
                }.getOrDefault(false)
            }
        if (candidates.isEmpty()) {
            _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
            return Result.failure(ConnectError.NoValidNodes)
        }
        val safeActiveNode = candidates.firstOrNull { it.id == initialNode.id } ?: candidates.first()

        _status.value = _status.value.copy(
            state = ConnectionState.CONNECTING,
            activeNode = safeActiveNode,
            backupNodes = candidates.filter { it.id != safeActiveNode.id && it.alive }.ifEmpty {
                candidates.filter { it.id != safeActiveNode.id }
            }.take(3),
            poolCount = candidates.size,
            lastError = null
        )

        val configJson = SingBoxConfigGen.generateMainConfig(
            settings = settings,
            poolNodes = candidates,
            activeNodeId = safeActiveNode.id,
            rulesetsDir = rulesetsDir,
            runtimeDir = runtimeDir
        )
        _lastConfigJson.value = configJson
        File(runtimeDir, "config.json").writeTextAtomically(configJson)
        File(runtimeDir, "tproxy.yml").writeTextAtomically(
            SingBoxConfigGen.generateHevTunnelConfig(
                socksPort = settings.mixedPort,
                password = settings.localProxyPassword
            )
        )

        // INVARIANT: every ID in activePoolIds is present in selector.outbounds
        activePoolIds = candidates.map { it.id }
        clashApi = ClashApiClient(settings.clashApiPort, settings.clashApiSecret)

        // Compute Android per-app split tunneling lists
        val excludedPkgs = LinkedHashSet<String>()
        if (settings.routing.appSplitEnabled && settings.routing.appTunnelMode == dev.pulsevpn.android.model.AppTunnelMode.BYPASS_SELECTED) {
            excludedPkgs.addAll(settings.routing.excludedPackages)
            for (preset in RoutingPresets.all) {
                if (settings.routing.presets[preset.id] == "direct") {
                    excludedPkgs.addAll(preset.packages)
                }
            }
        }
        val allowedPkgs = LinkedHashSet<String>()
        if (settings.routing.appSplitEnabled && settings.routing.appTunnelMode == dev.pulsevpn.android.model.AppTunnelMode.ONLY_SELECTED) {
            allowedPkgs.addAll(settings.routing.allowedPackages)
            for (preset in RoutingPresets.all) {
                if (settings.routing.presets[preset.id] == "proxy") {
                    allowedPkgs.addAll(preset.packages)
                }
            }
        }

        val intent = Intent(context, PulseVpnService::class.java).apply {
            action = PulseVpnService.ACTION_START
            putExtra(PulseVpnService.EXTRA_APP_SPLIT_ENABLED, settings.routing.appSplitEnabled)
            putExtra(PulseVpnService.EXTRA_APP_TUNNEL_MODE, settings.routing.appTunnelMode.name)
            putStringArrayListExtra(PulseVpnService.EXTRA_EXCLUDED_PKGS, ArrayList(excludedPkgs))
            putStringArrayListExtra(PulseVpnService.EXTRA_ALLOWED_PKGS, ArrayList(allowedPkgs))
        }

        val startRes = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.recoverCatching { e ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                val err = ConnectError.ForegroundNotAllowed(e.message)
                setError(err.message)
                throw err
            }
            setError(e.message ?: "Не удалось запустить VPN-сервис")
            throw e
        }

        if (startRes.isFailure) {
            return Result.failure(startRes.exceptionOrNull()!!)
        }

        connectingTimeoutJob?.cancel()
        connectingTimeoutJob = scope.launch {
            delay(CONNECTING_TIMEOUT_MS)
            if (_status.value.state == ConnectionState.CONNECTING) {
                setError("Таймаут запуска VPN-сервиса (20 с)")
            }
        }

        // Non-blocking post-connect housekeeping (subscriptions, .srs, cold metrics scan)
        launchPostConnectHousekeeping(settings)
        return Result.success(Unit)
    }

    private fun launchPostConnectHousekeeping(settings: AppSettings) {
        housekeepingJob?.cancel()
        housekeepingJob = scope.launch {
            // Give startup failover + TSPU 32KB check + first user connections 45s of uninterrupted LTE priority
            delay(45_000)
            if (!isConnected() || failoverMutex.isLocked) return@launch
            // 1. Download missing .srs rule-sets in background (applied on next connect)
            if (settings.splitRoutingEnabled || settings.adblockEnabled) {
                runCatching {
                    RuleSetManager.downloadMissing(
                        rulesetsDir,
                        includeRu = settings.splitRoutingEnabled && settings.routing.bypassRu,
                        includeAdblock = settings.adblockEnabled,
                        proxy = currentLocalProxy(settings)
                    )
                }
            }
            // 2. Refresh stale/empty subscriptions in background (direct-first, max 2 concurrent — never chokes active VPN!)
            val curActive = _status.value.activeNode
            if (settings.subAutoUpdateHours > 0 && !failoverMutex.isLocked && curActive?.alive == true) {
                val now = System.currentTimeMillis() / 1000
                val staleSec = settings.subAutoUpdateHours * 3600L
                val staleIds = db.listSubscriptions()
                    .filter { it.enabled && it.autoUpdate && (it.nodeCount == 0 || it.lastUpdated == null || now - it.lastUpdated >= staleSec) }
                    .map { it.id }
                    .toSet()
                if (staleIds.isNotEmpty()) {
                    pushLog("info", "subs", "Фоновое обновление ${staleIds.size} устаревших подписок...")
                    runCatching { fetcher.refreshSubscriptions(staleIds, maxConcurrency = 2) }
                }
            }
            // 3. Cold DB warm scan in background: only if active node is currently healthy & not failing over!
            delay(15_000)
            val activeNow = _status.value.activeNode
            if (!isConnected() || failoverMutex.isLocked || activeNow == null || !activeNow.alive || activeNow.failStreak > 0) return@launch
            val now = System.currentTimeMillis() / 1000
            val freshAlive = db.countFreshAliveNodes(now - 45 * 60)
            if (settings.autoSelectEnabled && freshAlive < 5 && !selector.scanProgress.value.running) {
                lastBgScanAtSec = now
                bgMaintenanceJob?.cancel()
                bgMaintenanceJob = scope.launch {
                    pushLog("info", "selector", "Лёгкий фоновый прогрев узлов (до 200, без прерывания туннеля)...")
                    runCatching { selector.scanAllNodes(db.loadSettings(), backgroundLimit = 200) }
                    if (isConnected() && !manualChoiceActive) {
                        val curNow = _status.value.activeNode
                        if (curNow != null && (!curNow.alive || curNow.failStreak > 0) && !curNow.pinned) {
                            performVerifiedFailover(curNow.id, closeConnections = true)
                        }
                    }
                }
            }
        }
    }

    fun disconnect() {
        connectingTimeoutJob?.cancel()
        connectingTimeoutJob = null
        keepAliveJob?.cancel()
        keepAliveJob = null
        monitorJob?.cancel()
        monitorJob = null
        housekeepingJob?.cancel()
        housekeepingJob = null
        bgMaintenanceJob?.cancel()
        bgMaintenanceJob = null
        if (selector.scanProgress.value.running) selector.cancelScan()
        val intent = Intent(context, PulseVpnService::class.java).apply {
            action = PulseVpnService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
        onServiceDisconnected()
    }

    fun onServiceConnected() {
        connectingTimeoutJob?.cancel()
        connectingTimeoutJob = null
        val nowSec = System.currentTimeMillis() / 1000
        // Keep lastSwitchAtSec = 0 so initial pool probe can immediately upgrade from a cold/slow first node!
        lastSwitchAtSec = 0L
        hotStandbyNodeId = null
        trafficErrorDetector.reset(_status.value.activeNode?.id)
        val cur = _status.value
        _status.value = cur.copy(
            state = ConnectionState.CONNECTED,
            connectedSince = cur.connectedSince ?: nowSec,
            lastError = null
        )
        PulseTileService.requestTileUpdate(context)
        startActiveKeepAlive()
        startMonitorLoop()
        triggerAutoIpCheck()
    }

    fun onKernelLost(reason: String) {
        connectingTimeoutJob?.cancel()
        connectingTimeoutJob = null
        keepAliveJob?.cancel()
        keepAliveJob = null
        monitorJob?.cancel()
        monitorJob = null
        clashApi = null
        pushLog("error", "watchdog", reason)
        _serviceReport.value = null
        _speedHistory.value = emptyList()
        _status.value = _status.value.copy(
            state = ConnectionState.ERROR,
            upBps = 0,
            downBps = 0,
            lastError = reason
        )
        PulseTileService.requestTileUpdate(context)
    }

    fun onServiceDisconnected(error: String? = null) {
        connectingTimeoutJob?.cancel()
        connectingTimeoutJob = null
        keepAliveJob?.cancel()
        keepAliveJob = null
        monitorJob?.cancel()
        monitorJob = null
        housekeepingJob?.cancel()
        housekeepingJob = null
        bgMaintenanceJob?.cancel()
        bgMaintenanceJob = null
        clashApi = null
        manualChoiceActive = false
        hotStandbyNodeId = null
        trafficErrorDetector.reset()
        selector.resetSwitchStreak()
        ServiceChecker.invalidate()
        _serviceReport.value = null
        synchronized(skippedNodeIds) { skippedNodeIds.clear() }
        _speedHistory.value = emptyList()
        _status.value = _status.value.copy(
            state = if (error != null) ConnectionState.ERROR else ConnectionState.DISCONNECTED,
            connectedSince = null,
            upBps = 0,
            downBps = 0,
            totalUp = 0,
            totalDown = 0,
            lastError = error
        )
        PulseTileService.requestTileUpdate(context)
    }

    fun updateTraffic(upBps: Long, downBps: Long, totalUp: Long, totalDown: Long) {
        val nextHist = (_speedHistory.value + downBps).takeLast(28)
        _speedHistory.value = nextHist
        _status.value = _status.value.copy(
            upBps = upBps,
            downBps = downBps,
            totalUp = totalUp,
            totalDown = totalDown
        )
    }

    fun setError(msg: String) {
        pushLog("error", "engine", msg)
        _status.value = _status.value.copy(state = ConnectionState.ERROR, lastError = msg)
        PulseTileService.requestTileUpdate(context)
    }

    suspend fun selectNode(nodeId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val node = db.getNode(nodeId) ?: return@withContext Result.failure(IllegalArgumentException("Узел не найден"))
        val settings = db.loadSettings().copy(selectedNodeId = nodeId)
        db.saveSettings(settings)
        manualChoiceActive = true
        synchronized(skippedNodeIds) { skippedNodeIds.remove(nodeId) }

        if (isConnected() && nodeId in activePoolIds) {
            hotSwitchNode(node, closeConnections = true)
        } else {
            connectAutopilot(nodeId)
        }
    }

    suspend fun hotSwitchNode(node: ProxyNode, closeConnections: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        switchMutex.withLock {
            val api = clashApi ?: return@withContext Result.failure(IllegalStateException("VPN не подключен"))
            if (node.id !in activePoolIds) {
                return@withContext Result.failure(IllegalStateException("Узел ${node.id} не входит в текущий selector"))
            }
            api.selectProxy(SingBoxConfigGen.PROXY_GROUP_TAG, node.id).onFailure { return@withContext Result.failure(it) }
            if (closeConnections) api.closeAllConnections()
            lastSwitchAtSec = System.currentTimeMillis() / 1000
            if (hotStandbyNodeId == node.id) hotStandbyNodeId = null
            trafficErrorDetector.reset(node.id)
            val settings = db.loadSettings()
            val isKnownZeroSvc = settings.autoSelect.serviceCheckEnabled &&
                ServiceChecker.isCachedZeroServices(node.id, settings.autoSelect.requiredServices)
            if (!isKnownZeroSvc) {
                db.setAutoState(PulseDb.KEY_LAST_GOOD_NODE, node.id)
            }
            pushLog("info", "selector", "Переключено на ${node.name} (${node.protocol.label}, ${node.latencyMs ?: 0} ms)")
            val poolNodes = db.getNodesByIds(activePoolIds)
                .sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
            val skippedCopy = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
            val nextBackups = pickDisplayBackups(poolNodes, node.id, skippedCopy, settings)
            _status.value = _status.value.copy(activeNode = node, backupNodes = nextBackups)
            PulseTileService.requestTileUpdate(context)
            PulseVpnService.notifyUpdate(context)
            // Skip blasting 6 concurrent IP-check sites on every automatic failover switch (avoids rate-limiting free nodes!)
            triggerAutoServiceCheck()
            Result.success(Unit)
        }
    }

    suspend fun switchToNextBest(): Result<ProxyNode> = withContext(Dispatchers.IO) {
        failoverMutex.withLock {
            val curId = _status.value.activeNode?.id
            if (curId != null) {
                synchronized(skippedNodeIds) { skippedNodeIds.add(curId) }
            }

            val api = clashApi
            if (api != null && curId != null && activePoolIds.size > 1) {
                val settings = db.loadSettings()
                val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
                val (winner, updatedPool) = selector.findVerifiedStandby(
                    settings = settings,
                    api = api,
                    poolIds = activePoolIds,
                    failedActiveId = curId,
                    preferredBackups = _status.value.backupNodes,
                    skippedIds = skippedSnap,
                    hotStandbyId = hotStandbyNodeId
                )
                if (updatedPool.isNotEmpty()) {
                    refreshPoolSummary(updatedPool)
                }
                if (winner != null) {
                    hotSwitchNode(winner, closeConnections = true).onFailure { return@withContext Result.failure(it) }
                    return@withContext Result.success(winner)
                }
            }

            val allPoolNodes = db.getNodesByIds(activePoolIds)
                .filter { !it.excluded }
                .sortedWith(
                    compareBy<ProxyNode> {
                        val s = db.loadSettings()
                        if (s.autoSelect.serviceCheckEnabled && ServiceChecker.isCachedZeroServices(it.id, s.autoSelect.requiredServices)) 1 else 0
                    }
                        .thenByDescending { it.alive }
                        .thenBy { it.score }
                )

            if (allPoolNodes.size <= 1) {
                return@withContext Result.failure(IllegalStateException("Нет запасных узлов в пуле"))
            }

            val next = synchronized(skippedNodeIds) {
                val unvisitedAlive = allPoolNodes.filter { it.id != curId && it.alive && it.id !in skippedNodeIds }
                val unvisitedAny = if (unvisitedAlive.isNotEmpty()) unvisitedAlive else {
                    allPoolNodes.filter { it.id != curId && it.id !in skippedNodeIds }
                }
                if (unvisitedAny.isNotEmpty()) {
                    unvisitedAny.first()
                } else {
                    skippedNodeIds.clear()
                    if (curId != null) skippedNodeIds.add(curId)
                    allPoolNodes.firstOrNull { it.id != curId && it.alive }
                        ?: allPoolNodes.firstOrNull { it.id != curId }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Нет запасных узлов в пуле"))

            // Skipping to next best keeps autopilot enabled (skippedNodeIds prevents jumping back to the old node)
            hotSwitchNode(next, closeConnections = true).onFailure { return@withContext Result.failure(it) }
            Result.success(next)
        }
    }

    suspend fun testActivePoolNow() {
        val api = clashApi ?: return
        val settings = db.loadSettings()
        val pool = selector.checkActivePool(settings, api, activePoolIds, layer = "L1_manual")
        lastFullPoolCheckSec = System.currentTimeMillis() / 1000
        refreshPoolSummary(pool)
    }

    /**
     * Stage 2 (L0): Independent lightweight active-node keep-alive with verified parallel failover.
     * - Runs every 5s when screen is ON and 15s when screen is OFF (fast 1.5s retry after first miss!).
     * - Detects BOTH dead nodes (consecutive fails) AND flapping/zombie nodes (>= 3 fails in last 5
     *   probes or 3 consecutive probes > 1800ms).
     * - Probes candidate backups in parallel BEFORE switching so failover ALWAYS lands on a verified
     *   live node, and closes dead sockets (closeConnections = true) so apps recover immediately!
     */
    /**
     * Feeds live sing-box log lines into the real-traffic error burst detector so overloaded
     * or dead active nodes wake up L0 immediately (or fail over directly on severe EOF storms).
     */
    fun onSingBoxLogLine(line: String) {
        if (!isConnected()) return
        val active = _status.value.activeNode ?: return
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000
        if (lastSwitchAtSec > 0L && nowSec - lastSwitchAtSec < L0_POST_SWITCH_GRACE_SEC) return

        when (trafficErrorDetector.onSingBoxLine(line, active.id, nowMs)) {
            TrafficErrorSignal.NONE -> return
            TrafficErrorSignal.WAKE_L0 -> {
                l0WakeupChannel.trySend(Unit)
            }
            TrafficErrorSignal.FAILOVER_EOF_BURST -> {
                if (manualChoiceActive || active.pinned) return
                scope.launch {
                    val settings = db.loadSettings()
                    if (!settings.autoSelectEnabled || _status.value.activeNode?.id != active.id) return@launch
                    val nowSec2 = System.currentTimeMillis() / 1000
                    db.penalizeNodeCooldown(active.id, nowSec2 + EOF_NODE_COOLDOWN_SEC)
                    ServiceChecker.markZeroServices(active.id, settings.autoSelect.requiredServices, nowSec2)
                    pushLog("warn", "keeper", "Шторм ошибок/обрывов на ${active.name} (кулдаун 20 мин) — ищем стабильную замену...")
                    performVerifiedFailover(active.id, closeConnections = true, requireServicesForRecovery = true)
                }
            }
        }
    }

    private fun startActiveKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            var consecutiveFails = 0
            var slowStreak = 0
            val recentOutcomes = ArrayDeque<Boolean>(5)
            var trackedId: String? = _status.value.activeNode?.id

            while (isActive && isConnected()) {
                val waitMs = when {
                    consecutiveFails > 0 -> L0_FAST_RETRY_DELAY_MS
                    isScreenOn -> L0_SCREEN_ON_INTERVAL_MS
                    else -> L0_SCREEN_OFF_INTERVAL_MS
                }
                withTimeoutOrNull(waitMs) { l0WakeupChannel.receive() }
                if (!isConnected()) break

                val api = clashApi ?: continue
                val activeNode = _status.value.activeNode ?: continue
                if (activeNode.id != trackedId) {
                    trackedId = activeNode.id
                    consecutiveFails = 0
                    slowStreak = 0
                    recentOutcomes.clear()
                }
                // Post-switch grace period: give freshly switched verified node 9s to settle app/LTE bursts
                val nowEpochSec = System.currentTimeMillis() / 1000
                if (lastSwitchAtSec > 0L && nowEpochSec - lastSwitchAtSec < L0_POST_SWITCH_GRACE_SEC) {
                    continue
                }

                val settings = db.loadSettings()
                val url1 = AutoSelector.normalizeProbeUrl(settings.autoSelect.testUrl)
                val url2 = settings.autoSelect.secondaryTestUrl.takeIf { it.isNotBlank() }
                    ?.let { AutoSelector.normalizeProbeUrl(it) }
                    ?: "http://www.gstatic.com/generate_204"

                val r1 = api.testDelay(activeNode.id, url1, timeoutMs = L0_PROBE_TIMEOUT_MS)
                val (usedUrl, probeRes) = if (r1.isSuccess || url1 == url2) {
                    url1 to r1
                } else {
                    url2 to api.testDelay(activeNode.id, url2, timeoutMs = 3_000)
                }

                // If failover/user already switched to a different node while our L0 probe was in flight, discard stale result!
                if (_status.value.activeNode?.id != activeNode.id) {
                    trackedId = _status.value.activeNode?.id
                    consecutiveFails = 0
                    slowStreak = 0
                    recentOutcomes.clear()
                    continue
                }

                val ok = probeRes.isSuccess
                val ms = probeRes.getOrNull()
                if (recentOutcomes.size >= 5) recentOutcomes.removeFirst()
                recentOutcomes.addLast(ok)

                if (ok && ms != null) {
                    consecutiveFails = 0
                    slowStreak = if (ms >= L0_SLOW_LATENCY_MS) slowStreak + 1 else 0
                    val updated = selector.recordSingleProbe(activeNode, true, ms, settings, usedUrl, "L0_keepalive")
                    val isKnownZeroSvc = settings.autoSelect.serviceCheckEnabled &&
                        ServiceChecker.isCachedZeroServices(activeNode.id, settings.autoSelect.requiredServices)
                    if (!isKnownZeroSvc) {
                        db.setAutoState(PulseDb.KEY_LAST_GOOD_NODE, activeNode.id)
                    }
                    if (_status.value.activeNode?.id == activeNode.id) {
                        _status.value = _status.value.copy(activeNode = updated)
                    }
                    if (!AutoSelector.shouldTriggerL0Failover(0, settings.autoSelect.failoverThreshold, recentOutcomes.toList(), slowStreak)) {
                        continue
                    }
                    pushLog("warn", "keeper", "L0: деградация ${activeNode.name} (пинг $ms ms, потерь ${recentOutcomes.count { !it }}/${recentOutcomes.size}) — ищем живую замену...")
                } else {
                    consecutiveFails++
                    slowStreak = 0
                    selector.recordSingleProbe(activeNode, false, null, settings, usedUrl, "L0_keepalive")
                    val threshold = settings.autoSelect.failoverThreshold.coerceIn(1, 10)
                    pushLog("warn", "keeper", "L0: активный узел ${activeNode.name} не ответил ($consecutiveFails/$threshold)")
                    if (!AutoSelector.shouldTriggerL0Failover(consecutiveFails, threshold, recentOutcomes.toList(), slowStreak)) {
                        continue
                    }
                }

                // Trigger verified parallel failover!
                val closingDead = !ok || recentOutcomes.count { !it } >= 3
                if (!ok) {
                    db.penalizeNodeCooldown(activeNode.id, System.currentTimeMillis() / 1000 + ZERO_SERVICE_COOLDOWN_SEC)
                }
                consecutiveFails = 0
                slowStreak = 0
                recentOutcomes.clear()

                val switched = performVerifiedFailover(activeNode.id, closeConnections = closingDead)
                if (switched != null) {
                    trackedId = switched.id
                }
            }
        }
    }

    /**
     * Probes candidate standbys in parallel waves inside config.json and switches to the fastest
     * verified live node — zero TUN restarts, zero blind switches to dead backups!
     */
    private suspend fun performVerifiedFailover(
        failedActiveId: String,
        closeConnections: Boolean,
        requireServicesForRecovery: Boolean = false
    ): ProxyNode? {
        if (!failoverMutex.tryLock()) return null
        return try {
            if (_status.value.activeNode?.id != failedActiveId) return null
            // Immediately cancel any background scanner so failover gets 100% of the mobile LTE radio & NAT table!
            bgMaintenanceJob?.cancel()
            bgMaintenanceJob = null
            if (selector.scanProgress.value.running) {
                selector.cancelScan()
            }
            val api = clashApi ?: return null
            val settings = db.loadSettings()
            val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
            pushLog("info", "keeper", "Поиск живой замены среди кандидатов...")
            val (winner, updatedPool) = selector.findVerifiedStandby(
                settings = settings,
                api = api,
                poolIds = activePoolIds,
                failedActiveId = failedActiveId,
                preferredBackups = _status.value.backupNodes,
                skippedIds = skippedSnap,
                hotStandbyId = hotStandbyNodeId
            )
            if (updatedPool.isNotEmpty()) {
                refreshPoolSummary(updatedPool)
            }
            if (winner != null) {
                pushLog("warn", "keeper", "Failover → ${winner.name} (${winner.latencyMs ?: 0} ms, проверен)")
                val res = hotSwitchNode(winner, closeConnections = closeConnections)
                if (res.isSuccess) return winner
            } else {
                // Before giving up, re-probe current node once in case it was a transient LTE hiccup.
                // Never treat a plain cp.cloudflare.com ping as recovery if failover was triggered by 0/3 service failure!
                val curNode = _status.value.activeNode
                if (curNode != null && curNode.id == failedActiveId) {
                    val servicesEnabled = settings.autoSelect.serviceCheckEnabled &&
                        ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()
                    if (requireServicesForRecovery && servicesEnabled) {
                        val recSvc = ServiceChecker.checkNodeViaClashApi(
                            api = api,
                            nodeId = curNode.id,
                            serviceIds = settings.autoSelect.requiredServices,
                            useCache = false
                        )
                        if (recSvc.passedCount > 0) {
                            _serviceReport.value = recSvc
                            pushLog("info", "keeper", "Сервисы на ${curNode.name} восстановились (${recSvc.passedCount}/${recSvc.results.size})")
                            return curNode
                        }
                    } else {
                        val url1 = AutoSelector.normalizeProbeUrl(settings.autoSelect.testUrl)
                        val recoverMs = api.testDelay(curNode.id, url1, 3_500).getOrNull()
                        if (recoverMs != null) {
                            val restored = selector.recordSingleProbe(curNode, true, recoverMs, settings, url1, "L0_recover")
                            if (!servicesEnabled || !ServiceChecker.isCachedZeroServices(curNode.id, settings.autoSelect.requiredServices)) {
                                db.setAutoState(PulseDb.KEY_LAST_GOOD_NODE, curNode.id)
                            }
                            _status.value = _status.value.copy(activeNode = restored)
                            pushLog("info", "keeper", "Текущий узел ${curNode.name} восстановился ($recoverMs ms)")
                            return restored
                        }
                    }
                }
                // All 250 in-config candidates are exhausted: try seamless make-before-break reload
                // with fresher nodes from SQLite (zero TUN drop, 0% battery overhead when pool is healthy)
                if (!tryReloadExhaustedPool(settings, failedActiveId)) {
                    pushLog("error", "keeper", "Ни один из проверенных резервов не ответил — проверьте интернет или обновите подписки")
                }
            }
            null
        } finally {
            failoverMutex.unlock()
        }
    }

    /**
     * When all 250 outbounds inside the running config.json are exhausted, rebuilds config.json
     * from fresher DB candidates (populated by background scans/sub refreshes) and triggers
     * make-before-break kernel reload via PulseVpnService.reloadPool().
     */
    private suspend fun tryReloadExhaustedPool(settings: AppSettings, failedActiveId: String): Boolean {
        if (!isConnected() || !settings.autoSelectEnabled || manualChoiceActive) return false
        val nowSec = System.currentTimeMillis() / 1000
        if (nowSec - lastPoolReloadAtSec < POOL_RELOAD_COOLDOWN_SEC) return false

        // Make sure background scan is stopped and failed node is penalized BEFORE rebuilding pool
        bgMaintenanceJob?.cancel()
        bgMaintenanceJob = null
        if (selector.scanProgress.value.running) selector.cancelScan()
        db.penalizeNodeCooldown(failedActiveId, nowSec + ZERO_SERVICE_COOLDOWN_SEC)

        val oldSet = activePoolIds.toSet()
        val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
        val newCandidates = selector.buildCandidateSet(settings, activeId = null)
            .distinctBy { it.id }
            .filter { it.id != failedActiveId }
            .filter {
                runCatching {
                    SingBoxConfigGen.sanitizeAndValidateOutbound(org.json.JSONObject(it.singboxOutboundJson)) != null
                }.getOrDefault(false)
            }
        if (newCandidates.isEmpty()) return false

        val novelNodes = newCandidates.filter { it.id !in oldSet }
        val freshAliveNovel = novelNodes.count { it.alive && (it.cooldownUntil == null || it.cooldownUntil <= nowSec) }
        if (novelNodes.size < 10 && freshAliveNovel < 3) {
            // Don't spawn a heavy 200-node scanner inside a dead failover loop (it chokes LTE!).
            // Let the user's next L0 cycle recover cleanly once network stabilizes.
            return false
        }

        val checkServices = settings.autoSelect.serviceCheckEnabled &&
            ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()
        fun isGoodStart(n: ProxyNode): Boolean =
            n.id !in skippedSnap &&
                (n.cooldownUntil == null || n.cooldownUntil <= nowSec) &&
                (!checkServices || !ServiceChecker.isCachedZeroServices(n.id, settings.autoSelect.requiredServices, nowSec))

        val nextActive = newCandidates.firstOrNull { it.alive && isGoodStart(it) }
            ?: newCandidates.firstOrNull { isGoodStart(it) }
            ?: newCandidates.first()

        val configJson = SingBoxConfigGen.generateMainConfig(
            settings = settings,
            poolNodes = newCandidates,
            activeNodeId = nextActive.id,
            rulesetsDir = rulesetsDir,
            runtimeDir = runtimeDir
        )
        _lastConfigJson.value = configJson
        File(runtimeDir, "config.json").writeTextAtomically(configJson)
        activePoolIds = newCandidates.map { it.id }
        lastPoolReloadAtSec = nowSec
        hotStandbyNodeId = null
        trafficErrorDetector.reset(nextActive.id)

        _status.value = _status.value.copy(
            activeNode = nextActive,
            backupNodes = pickDisplayBackups(newCandidates, nextActive.id, skippedSnap, settings),
            poolCount = newCandidates.size
        )
        pushLog("warn", "keeper", "Пул из ${oldSet.size} узлов исчерпан — тихая подгрузка ${novelNodes.size} свежих узлов без обрыва VPN...")
        return PulseVpnService.reloadPool(context)
    }

    private suspend fun rescueExhaustedPoolInPlace(failedActiveId: String) {
        performVerifiedFailover(failedActiveId, closeConnections = true)
    }

    /**
     * Detects active real-time UDP streams (voice/video calls, WebRTC, gaming) while IGNORING
     * DNS (53) and HTTP/3 QUIC (80/443) sockets that browsers/YouTube keep open for minutes.
     */
    private fun hasActiveUdpConnections(): Boolean {
        val conns = clashApi?.getConnections()?.getOrNull()?.connections ?: return false
        return conns.any {
            it.network.equals("udp", ignoreCase = true) &&
                !it.isDirect &&
                it.destinationPort !in setOf("53", "80", "443")
        }
    }

    fun onNetworkChangedOrScreenWake(clearCooldowns: Boolean = false) {
        if (clearCooldowns) {
            scope.launch {
                val cleared = db.clearAllCooldowns()
                if (cleared > 0) {
                    pushLog("info", "network", "Сброшен cooldown у $cleared узлов после восстановления сети")
                }
            }
        }
        if (!isConnected()) return
        scope.launch {
            delay(1500)
            val api = clashApi ?: return@launch
            val settings = db.loadSettings()
            pushLog("info", "network", "Сеть обновилась — быстрая перепроверка пула")
            val pool = selector.checkActivePool(settings, api, activePoolIds, layer = "L1_netchange")
            lastFullPoolCheckSec = System.currentTimeMillis() / 1000
            refreshPoolSummary(pool)
            val active = _status.value.activeNode ?: return@launch
            val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
            val nowSec = System.currentTimeMillis() / 1000
            when (
                val dec = selector.decideSwitch(
                    settings = settings,
                    activeNode = active,
                    pool = pool,
                    skippedIds = skippedSnap,
                    manualChoiceActive = manualChoiceActive,
                    nowSec = nowSec,
                    lastSwitchAtSec = lastSwitchAtSec,
                    activeUdp = false
                )
            ) {
                is AutoSelector.EvalDecision.Switch -> {
                    if (dec.closeConnections) {
                        performVerifiedFailover(active.id, closeConnections = true)
                    } else {
                        val servicesEnabled = settings.autoSelect.serviceCheckEnabled &&
                            ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()
                        val allowed = if (servicesEnabled) {
                            val candRep = ServiceChecker.checkNodeViaClashApi(api, dec.node.id, settings.autoSelect.requiredServices)
                            val curPassed = _serviceReport.value?.takeIf { it.nodeId == active.id }?.passedCount ?: 1
                            candRep.passedCount > 0 && (candRep.allOk || candRep.passedCount >= curPassed)
                        } else true
                        if (allowed) {
                            pushLog("info", "selector", dec.reason)
                            hotSwitchNode(dec.node, closeConnections = false)
                        }
                    }
                }
                is AutoSelector.EvalDecision.PoolExhausted -> {
                    if (settings.autoSelectEnabled) {
                        rescueExhaustedPoolInPlace(active.id)
                    }
                }
                AutoSelector.EvalDecision.Keep -> {
                    api.closeAllConnections()
                }
            }
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            val connectedAtSec = System.currentTimeMillis() / 1000
            if (lastBgScanAtSec == 0L) lastBgScanAtSec = connectedAtSec
            if (lastBgSubRefreshAtSec == 0L) lastBgSubRefreshAtSec = connectedAtSec

            // Fast initial check right after connecting:
            // 1) Immediately probe ONLY the active node (<=2.5s); if dead -> instant failover!
            // 2) Immediately check required services on active node (BEFORE probing backups, saving ~10s!).
            // 3) ONLY after landing on a verified working node, quickly populate top-8 backup chips.
            delay(350)
            runCatching {
                val initApi = clashApi ?: return@runCatching
                val initSettings = db.loadSettings()
                var currentActive = _status.value.activeNode

                if (currentActive != null) {
                    val url1 = AutoSelector.normalizeProbeUrl(initSettings.autoSelect.testUrl)
                    val url2 = initSettings.autoSelect.secondaryTestUrl.takeIf { it.isNotBlank() }
                        ?.let { AutoSelector.normalizeProbeUrl(it) }
                        ?: "http://www.gstatic.com/generate_204"
                    val r1 = initApi.testDelay(currentActive.id, url1, timeoutMs = 2_500)
                    val (usedUrl, probeRes) = if (r1.isSuccess || url1 == url2) {
                        url1 to r1
                    } else {
                        url2 to initApi.testDelay(currentActive.id, url2, timeoutMs = 2_200)
                    }
                    val aliveNow = probeRes.isSuccess
                    val msNow = probeRes.getOrNull()
                    currentActive = selector.recordSingleProbe(currentActive, aliveNow, msNow, initSettings, usedUrl, "L1_init")
                    if (_status.value.activeNode?.id == currentActive.id) {
                        _status.value = _status.value.copy(activeNode = currentActive)
                    }
                    if (!aliveNow && initSettings.autoSelectEnabled && !manualChoiceActive && !currentActive.pinned) {
                        pushLog("warn", "selector", "Стартовая нода ${currentActive.name} не ответила — ищем живую замену...")
                        val rescued = performVerifiedFailover(currentActive.id, closeConnections = true)
                        if (rescued != null) {
                            currentActive = rescued
                        }
                    } else if (aliveNow && initSettings.autoSelectEnabled && !manualChoiceActive && !currentActive.pinned) {
                        // Immediately check required services BEFORE probing backups so broken/DPI-blocked nodes fail over in ~2s!
                        val svcReport = verifyActiveServicesNow()
                        val severeServiceFail = svcReport != null && (svcReport.passedCount == 0 || svcReport.failedLabels.size >= 2)
                        if (severeServiceFail) {
                            if (svcReport!!.passedCount == 0) {
                                db.penalizeNodeCooldown(currentActive.id, System.currentTimeMillis() / 1000 + ZERO_SERVICE_COOLDOWN_SEC)
                            }
                            pushLog("warn", "selector", "На стартовой ноде ${currentActive.name} недоступны: ${svcReport.failedLabels.joinToString(", ")} — подбираем рабочую...")
                            val rescued = performVerifiedFailover(currentActive.id, closeConnections = true, requireServicesForRecovery = true)
                            if (rescued != null) {
                                currentActive = rescued
                            }
                        } else {
                            // Also verify >16 KB real data transfer on startup node to catch TSPU 16 KB blackholes immediately!
                            val proxy = currentLocalProxy(initSettings)
                            if (proxy != null && !ServiceChecker.verifyRealDataTransfer(proxy)) {
                                val nowSec = System.currentTimeMillis() / 1000
                                db.penalizeNodeCooldown(currentActive.id, nowSec + EOF_NODE_COOLDOWN_SEC)
                                ServiceChecker.markZeroServices(currentActive.id, initSettings.autoSelect.requiredServices, nowSec)
                                pushLog("warn", "keeper", "Стартовая нода ${currentActive.name} режет трафик >16 КБ (TSPU) — подбираем рабочую...")
                                val rescued = performVerifiedFailover(currentActive.id, closeConnections = true, requireServicesForRecovery = true)
                                if (rescued != null) {
                                    currentActive = rescued
                                }
                            }
                        }
                    } else if (aliveNow) {
                        verifyActiveServicesNow()
                    }
                }

                // Populate backup chips quickly using top-8 other candidates (single-URL 2.5s fast probe)
                val activeAfterRescue = _status.value.activeNode
                val backupProbeIds = activePoolIds.filter { it != activeAfterRescue?.id }.take(8)
                val initPool = if (backupProbeIds.isNotEmpty()) {
                    selector.checkActivePool(initSettings, initApi, activePoolIds, targetIds = backupProbeIds, layer = "L1_init")
                } else {
                    db.getNodesByIds(activePoolIds).sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
                }
                lastFullPoolCheckSec = System.currentTimeMillis() / 1000
                refreshPoolSummary(initPool)

                val initActive = _status.value.activeNode
                if (initActive != null && initActive.alive && initSettings.autoSelectEnabled && !manualChoiceActive && !initActive.pinned) {
                    val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
                    val bestLive = initPool.firstOrNull { it.id != initActive.id && it.alive && !it.excluded && it.id !in skippedSnap }
                    val activeSlow = (initActive.latencyMs ?: 9999) >= 800
                    if (bestLive != null && (activeSlow || (initActive.latencyMs ?: 9999) - (bestLive.latencyMs ?: 9999) >= 250)) {
                        val servicesEnabled = initSettings.autoSelect.serviceCheckEnabled &&
                            ServiceChecker.resolveSpecs(initSettings.autoSelect.requiredServices).isNotEmpty()
                        val curPassed = _serviceReport.value?.takeIf { it.nodeId == initActive.id }?.passedCount ?: 1
                        val candOk = if (servicesEnabled) {
                            val candRep = ServiceChecker.checkNodeViaClashApi(initApi, bestLive.id, initSettings.autoSelect.requiredServices)
                            candRep.allOk || candRep.passedCount >= curPassed
                        } else true
                        if (candOk) {
                            pushLog("info", "selector", "Быстрая оптимизация старта → ${bestLive.name} (${bestLive.latencyMs ?: 0} ms)")
                            hotSwitchNode(bestLive, closeConnections = false)
                        }
                    }
                }
            }

            var monitorCycle = 0
            var consecutiveServiceFails = 0
            var lastStandbyWarmSec = 0L
            while (isConnected()) {
                val settings = db.loadSettings()
                val intervalMs = settings.autoSelect.checkIntervalSecs.coerceIn(10, 300) * 1000L
                delay(intervalMs)
                if (!isConnected()) break

                // Battery saver: skip heavy pool checks while screen is off (L0 keep-alive stays active at 15s!)
                if (settings.autoSelect.pauseOnScreenOff && !isScreenOn) continue

                val api = clashApi ?: continue
                val nowSec = System.currentTimeMillis() / 1000
                monitorCycle++

                // Two-tier probing: light check (active + top 3 backups) every cycle,
                // full top-pool check every 5 minutes, if active node is degraded, OR if fewer than 2 backups are alive!
                val curActive = _status.value.activeNode
                val aliveBackups = _status.value.backupNodes.count { it.alive && !it.excluded }
                val activeDegraded = curActive == null || !curActive.alive || curActive.failStreak > 0 || (curActive.latencyMs ?: 0) >= 800
                val fullDue = (nowSec - lastFullPoolCheckSec >= FULL_POOL_CHECK_INTERVAL_SEC) || activeDegraded || aliveBackups < 2
                val targetIds = if (fullDue) {
                    null
                } else {
                    (listOfNotNull(curActive?.id) + _status.value.backupNodes.take(3).map { it.id })
                        .distinct()
                        .ifEmpty { null }
                }

                val pool = runCatching {
                    selector.checkActivePool(
                        settings = settings,
                        api = api,
                        poolIds = activePoolIds,
                        targetIds = targetIds,
                        layer = if (targetIds == null) "L2_full" else "L1_light"
                    )
                }.getOrNull() ?: continue
                if (targetIds == null) {
                    lastFullPoolCheckSec = nowSec
                }
                refreshPoolSummary(pool)
                val active = _status.value.activeNode ?: continue
                val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
                val activeUdp = hasActiveUdpConnections()
                val servicesEnabled = settings.autoSelect.serviceCheckEnabled &&
                    ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()

                var switchedThisCycle = false
                when (
                    val dec = selector.decideSwitch(
                        settings = settings,
                        activeNode = active,
                        pool = pool,
                        skippedIds = skippedSnap,
                        manualChoiceActive = manualChoiceActive,
                        nowSec = nowSec,
                        lastSwitchAtSec = lastSwitchAtSec,
                        activeUdp = activeUdp
                    )
                ) {
                    is AutoSelector.EvalDecision.Switch -> {
                        if (dec.closeConnections) {
                            // Always route failover through mutex-guarded verified search (never blindly switch to a 0/3 bank-relay node!)
                            val rescued = performVerifiedFailover(active.id, closeConnections = true)
                            if (rescued != null) {
                                consecutiveServiceFails = 0
                                switchedThisCycle = true
                            }
                        } else {
                            // Before smooth upgrade, verify the faster candidate actually opens required services
                            val allowed = if (servicesEnabled) {
                                val candReport = ServiceChecker.checkNodeViaClashApi(api, dec.node.id, settings.autoSelect.requiredServices)
                                val curPassed = _serviceReport.value?.takeIf { it.nodeId == active.id }?.passedCount ?: 1
                                if (candReport.passedCount > 0 && (candReport.allOk || candReport.passedCount >= curPassed)) {
                                    true
                                } else {
                                    pushLog("info", "selector", "Апгрейд на ${dec.node.name} отклонён: не отвечают ${candReport.failedLabels.joinToString(", ")}")
                                    false
                                }
                            } else true

                            if (allowed) {
                                pushLog("info", "selector", dec.reason)
                                hotSwitchNode(dec.node, false)
                                consecutiveServiceFails = 0
                                switchedThisCycle = true
                            }
                        }
                    }
                    is AutoSelector.EvalDecision.PoolExhausted -> {
                        if (settings.autoSelectEnabled) {
                            rescueExhaustedPoolInPlace(active.id)
                            consecutiveServiceFails = 0
                            switchedThisCycle = true
                        }
                    }
                    AutoSelector.EvalDecision.Keep -> {}
                }

                // Periodic service reachability check on active node:
                // - Every cycle (~30s) if active node is currently stuck at 0/N services so we escape fast
                // - Every 2nd cycle (~60s) for healthy nodes to save mobile battery & data
                val activeKnownZeroSvc = _serviceReport.value?.takeIf { it.nodeId == active.id }?.let {
                    it.results.isNotEmpty() && it.passedCount == 0
                } == true
                if (!switchedThisCycle && servicesEnabled && (activeKnownZeroSvc || monitorCycle % 2 == 0)) {
                    val rep = verifyActiveServicesNow()
                    if (rep != null) {
                        val severeFail = rep.passedCount == 0 || rep.failedLabels.size >= 2
                        if (rep.allOk || !severeFail) {
                            consecutiveServiceFails = 0
                        } else {
                            consecutiveServiceFails++
                            val neededFails = if (rep.passedCount == 0) 1 else 2
                            pushLog("warn", "selector", "Сервисы на ${active.name}: не отвечают ${rep.failedLabels.joinToString(", ")} ($consecutiveServiceFails/$neededFails)")
                            if (settings.autoSelectEnabled && !manualChoiceActive && !active.pinned && consecutiveServiceFails >= neededFails) {
                                consecutiveServiceFails = 0
                                if (rep.passedCount == 0) {
                                    db.penalizeNodeCooldown(active.id, System.currentTimeMillis() / 1000 + ZERO_SERVICE_COOLDOWN_SEC)
                                }
                                val rescued = performVerifiedFailover(
                                    active.id,
                                    closeConnections = true,
                                    requireServicesForRecovery = true
                                )
                                if (rescued != null) switchedThisCycle = true
                            }
                        }
                    }
                }

                // Battery-friendly Hot-Standby Warming (screen ON only, max 1 backup every 2.5 min,
                // piggybacked on the existing monitor cycle so LTE radio never wakes up extra times!)
                if (!switchedThisCycle && servicesEnabled && isScreenOn && settings.autoSelectEnabled) {
                    val curStandby = hotStandbyNodeId
                    val curStandbyFresh = curStandby != null &&
                        curStandby != active.id &&
                        curStandby in activePoolIds &&
                        ServiceChecker.isCachedPassingServices(curStandby, settings.autoSelect.requiredServices, nowSec)
                    if (!curStandbyFresh && nowSec - lastStandbyWarmSec >= STANDBY_WARM_INTERVAL_SEC) {
                        val candidate = _status.value.backupNodes.firstOrNull {
                            it.id != active.id &&
                                it.alive &&
                                !it.excluded &&
                                it.id !in skippedSnap &&
                                !ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, nowSec)
                        }
                        if (candidate != null) {
                            lastStandbyWarmSec = nowSec
                            val standbyRep = runCatching {
                                ServiceChecker.checkNodeViaClashApi(
                                    api = api,
                                    nodeId = candidate.id,
                                    serviceIds = settings.autoSelect.requiredServices,
                                    useCache = true
                                )
                            }.getOrNull()
                            if (standbyRep != null && standbyRep.results.isNotEmpty()) {
                                if (standbyRep.allOk || standbyRep.passedCount * 2 >= standbyRep.results.size) {
                                    hotStandbyNodeId = candidate.id
                                } else if (standbyRep.passedCount == 0) {
                                    db.penalizeNodeCooldown(candidate.id, nowSec + ZERO_SERVICE_COOLDOWN_SEC)
                                }
                            }
                        }
                    }
                }

                // === 24/7 Autonomous Self-Healing Maintenance (NEVER restarts TUN!) ===
                if (!settings.autoSelectEnabled || !isConnected()) continue

                // 1) Scheduled background subscription refresh (direct-first, max 2 concurrent, ONLY when not failing over!)
                if (settings.subAutoUpdateHours > 0 && !failoverMutex.isLocked && active.alive) {
                    val subIntervalSec = settings.subAutoUpdateHours.coerceAtLeast(1) * 3600L
                    if (nowSec - lastBgSubRefreshAtSec >= subIntervalSec) {
                        lastBgSubRefreshAtSec = nowSec
                        val autoIds = db.listSubscriptions()
                            .filter { it.enabled && it.autoUpdate }
                            .map { it.id }
                            .toSet()
                        if (autoIds.isNotEmpty()) {
                            scope.launch {
                                pushLog("info", "subs", "Автопилот 24/7: фоновое обновление ${autoIds.size} подписок...")
                                runCatching { fetcher.refreshSubscriptions(autoIds, maxConcurrency = 2) }
                            }
                        }
                    }
                }

                // 2) Proactive background scan ONLY when active node is healthy & not failing over (never choke mobile LTE!)
                val aliveInPool = pool.count { it.alive && !it.excluded }
                val activeHealthyNow = active.alive && active.failStreak == 0 && !failoverMutex.isLocked
                val lowPool = aliveInPool <= 5 && (nowSec - lastBgScanAtSec >= 15 * 60)
                val periodicDue = (nowSec - lastBgScanAtSec >= 90 * 60)
                if (activeHealthyNow && (lowPool || periodicDue) && !selector.scanProgress.value.running) {
                    lastBgScanAtSec = nowSec
                    val reason = if (lowPool) "в пуле осталось мало живых ($aliveInPool)" else "плановое освежение базы"
                    bgMaintenanceJob?.cancel()
                    bgMaintenanceJob = scope.launch {
                        pushLog("info", "selector", "Автопилот 24/7: лёгкий фоновый скан ($reason)...")
                        val scanRes = runCatching { selector.scanAllNodes(db.loadSettings(), backgroundLimit = 200) }.getOrNull()
                        if (scanRes != null && isConnected() && !manualChoiceActive) {
                            val curNow = _status.value.activeNode
                            if (curNow != null && (!curNow.alive || curNow.failStreak > 0) && !curNow.pinned) {
                                performVerifiedFailover(curNow.id, closeConnections = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun pickDisplayBackups(
        pool: List<ProxyNode>,
        activeId: String?,
        skippedSnap: Set<String>,
        settings: AppSettings
    ): List<ProxyNode> {
        val checkServices = settings.autoSelect.serviceCheckEnabled &&
            ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices).isNotEmpty()
        val now = System.currentTimeMillis() / 1000
        val base = pool.filter { it.id != activeId && it.alive && !it.excluded }
        val nonZero = if (checkServices) {
            base.filter { !ServiceChecker.isCachedZeroServices(it.id, settings.autoSelect.requiredServices, now) }
        } else {
            base
        }
        val preferred = nonZero.filter { it.id !in skippedSnap }
            .ifEmpty { nonZero }
            .ifEmpty { base.filter { it.id !in skippedSnap } }
            .ifEmpty { base }
        return preferred.take(3)
    }

    private fun refreshPoolSummary(pool: List<ProxyNode>) {
        val curId = _status.value.activeNode?.id
        val updatedActive = pool.firstOrNull { it.id == curId } ?: _status.value.activeNode
        val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
        val settings = db.loadSettings()
        val backups = pickDisplayBackups(pool, curId, skippedSnap, settings)
        val lats = pool.filter { it.alive && it.latencyMs != null }.mapNotNull { it.latencyMs }
        val avg = if (lats.isEmpty()) null else lats.sum() / lats.size
        _status.value = _status.value.copy(
            activeNode = updatedActive,
            backupNodes = backups,
            poolCount = pool.size,
            avgPoolLatencyMs = avg
        )
        PulseVpnService.notifyUpdate(context)
    }

    fun triggerAutoServiceCheck() {
        serviceCheckJob?.cancel()
        serviceCheckJob = scope.launch {
            val settings = db.loadSettings()
            val activeNode = _status.value.activeNode ?: return@launch
            val activeId = activeNode.id
            if (settings.autoSelect.serviceCheckEnabled) {
                val nowSec = System.currentTimeMillis() / 1000
                val cached = ServiceChecker.getCachedReport(activeId, settings.autoSelect.requiredServices, nowSec)
                if (cached != null && nowSec - cached.checkedAtSec < 30) {
                    _serviceReport.value = cached
                } else {
                    delay(1800)
                    verifyActiveServicesNow()
                }
            }
            // TSPU 16 KB blackhole check right after switching: catches servers that pass tiny 400B 204
            // probes but silently blackhole real traffic >16 KB (common on Russian mobile LTE!)
            delay(1200)
            if (!isConnected() || _status.value.activeNode?.id != activeId) return@launch
            if (settings.autoSelectEnabled && !manualChoiceActive && !activeNode.pinned) {
                val proxy = currentLocalProxy(settings) ?: return@launch
                val dataOk = ServiceChecker.verifyRealDataTransfer(proxy)
                if (!dataOk && isConnected() && _status.value.activeNode?.id == activeId) {
                    val nowSec = System.currentTimeMillis() / 1000
                    db.penalizeNodeCooldown(activeId, nowSec + EOF_NODE_COOLDOWN_SEC)
                    ServiceChecker.markZeroServices(activeId, settings.autoSelect.requiredServices, nowSec)
                    pushLog("warn", "keeper", "Узел ${activeNode.name} режет трафик >16 КБ (TSPU/таймаут) — кулдаун 20 мин и смена...")
                    performVerifiedFailover(activeId, closeConnections = true, requireServicesForRecovery = true)
                }
            }
        }
    }

    suspend fun verifyActiveServicesNow(): NodeServiceReport? {
        val settings = db.loadSettings()
        if (!settings.autoSelect.serviceCheckEnabled) {
            _serviceReport.value = null
            return null
        }
        val required = ServiceChecker.resolveSpecs(settings.autoSelect.requiredServices)
        if (required.isEmpty()) {
            _serviceReport.value = null
            return null
        }
        val activeId = _status.value.activeNode?.id ?: return null
        val proxy = currentLocalProxy(settings) ?: return null
        val rep = ServiceChecker.checkActiveViaLocalProxy(proxy, activeId, settings.autoSelect.requiredServices)
        if (_status.value.activeNode?.id == activeId) {
            _serviceReport.value = rep
        }
        return rep
    }

    fun triggerAutoIpCheck() {
        ipCheckJob?.cancel()
        ipCheckJob = scope.launch {
            delay(10_000)
            if (!isConnected() || failoverMutex.isLocked) return@launch
            runMultiIpCheckNow()
        }
    }

    suspend fun runMultiIpCheckNow(): MultiIpCheckResult {
        val res = NetworkCheck.runMultiSiteCheck(currentLocalProxy())
        _multiIpCheck.value = res
        return res
    }

    suspend fun getLiveConnections(): List<LiveConnection> = withContext(Dispatchers.IO) {
        clashApi?.getConnections()?.getOrNull()?.connections ?: emptyList()
    }

    fun exportProfileJson(includeSubs: Boolean): String {
        val settings = db.loadSettings().copy(
            selectedNodeId = null,
            clashApiSecret = "",
            localProxyPassword = "",
            customHwid = ""
        )
        val subs = if (includeSubs) {
            db.listSubscriptions().map { ExportedSub(it.name, it.url, it.enabled, it.autoUpdate) }
        } else emptyList()
        return jsonCodec.encodeToString(AndroidProfileBundle(settings = settings, subscriptions = subs))
    }

    suspend fun importProfileJson(raw: String, importSubs: Boolean): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val bundle = jsonCodec.decodeFromString<AndroidProfileBundle>(raw)
        require(bundle.version in 1..CURRENT_PROFILE_SCHEMA_VERSION) {
            "Профиль создан более новой версией приложения (v${bundle.version})"
        }
        val cur = db.loadSettings()
        val sanitized = bundle.settings.sanitized().copy(
            clashApiSecret = cur.clashApiSecret,
            localProxyPassword = cur.localProxyPassword
        )
        db.saveSettings(sanitized)
        var added = 0
        var skipped = 0
        if (importSubs) {
            val existingUrls = db.listSubscriptions().mapTo(HashSet()) { PulseDb.normalizeSubUrl(it.url) }
            val newIds = mutableSetOf<String>()
            for (s in bundle.subscriptions) {
                val cleanUrl = s.url.trim()
                if (cleanUrl.isEmpty()) continue
                if (!existingUrls.add(PulseDb.normalizeSubUrl(cleanUrl))) {
                    skipped++
                } else {
                    val created = db.addSubscription(s.name.ifBlank { "Автоопределение..." }, cleanUrl, s.enabled, s.autoUpdate)
                    newIds.add(created.id)
                    added++
                }
            }
            if (newIds.isNotEmpty()) fetcher.refreshSubscriptions(newIds)
        }
        added to skipped
    }
}
