package dev.pulsevpn.android.engine

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.data.RoutingPresets
import dev.pulsevpn.android.data.SubscriptionFetcher
import dev.pulsevpn.android.model.AndroidProfileBundle
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.ConnectionState
import dev.pulsevpn.android.model.EngineStatus
import dev.pulsevpn.android.model.ExportedSub
import dev.pulsevpn.android.model.LiveConnection
import dev.pulsevpn.android.model.LogEntry
import dev.pulsevpn.android.model.MultiIpCheckResult
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.service.PulseTileService
import dev.pulsevpn.android.service.PulseVpnService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.ArrayDeque

class VpnEngineController(
    private val context: Context,
    val db: PulseDb,
    val fetcher: SubscriptionFetcher
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val singboxBin: File = File(context.applicationInfo.nativeLibraryDir, "libsingbox.so")
    val runtimeDir: File = File(context.filesDir, "runtime").apply { mkdirs() }
    val rulesetsDir: File = File(context.filesDir, "rulesets").apply { mkdirs() }

    private val logsBuffer = ArrayDeque<LogEntry>(400)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status

    private val _multiIpCheck = MutableStateFlow<MultiIpCheckResult?>(null)
    val multiIpCheck: StateFlow<MultiIpCheckResult?> = _multiIpCheck

    private val _lastConfigJson = MutableStateFlow("")
    val lastConfigJson: StateFlow<String> = _lastConfigJson

    private val _speedHistory = MutableStateFlow<List<Long>>(emptyList())
    val speedHistory: StateFlow<List<Long>> = _speedHistory

    private val connectMutex = Mutex()
    private val skippedNodeIds = LinkedHashSet<String>()
    @Volatile private var manualChoiceActive: Boolean = false

    val selector = AutoSelector(db, singboxBin, runtimeDir) { level, src, msg ->
        pushLog(level, src, msg)
    }

    @Volatile var activePoolIds: List<String> = emptyList()
    @Volatile var clashApi: ClashApiClient? = null
    @Volatile var isScreenOn: Boolean = true

    private var monitorJob: Job? = null
    private var ipCheckJob: Job? = null
    private var bgMaintenanceJob: Job? = null
    @Volatile private var lastBgScanAtSec: Long = 0L
    @Volatile private var lastBgSubRefreshAtSec: Long = 0L
    private val jsonCodec = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun pushLog(level: String, source: String, message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        synchronized(logsBuffer) {
            if (logsBuffer.size >= 350) logsBuffer.removeFirst()
            logsBuffer.addLast(LogEntry(System.currentTimeMillis() / 1000, level, source, trimmed))
            _logs.value = logsBuffer.toList().reversed()
        }
    }

    fun clearLogs() {
        synchronized(logsBuffer) {
            logsBuffer.clear()
            _logs.value = emptyList()
        }
    }

    fun isConnected(): Boolean =
        _status.value.state == ConnectionState.CONNECTED || _status.value.state == ConnectionState.RECONNECTING

    fun warmUpOnStart() {
        scope.launch {
            delay(1500)
            val settings = db.loadSettings()
            if (!settings.autoSelectEnabled || isConnected()) return@launch
            val nodes = db.listNodes(onlyEnabledSubs = true)
            if (nodes.isEmpty()) return@launch
            val now = System.currentTimeMillis() / 1000
            val freshAlive = nodes.count { it.alive && !it.excluded && (it.lastTested != null && now - it.lastTested < 30 * 60) }
            if (freshAlive < 5) {
                pushLog("info", "selector", "Фоновый прогрев пула при запуске...")
                selector.scanAllNodes(settings)
            }
        }
    }

    /**
     * Full Zero-Touch Autopilot Connect:
     * 1. Checks Android VPN consent.
     * 2. Refreshes stale/empty subscriptions.
     * 3. Downloads missing .srs rulesets (RU bypass / AdBlock).
     * 4. Auto-scans all nodes if < 5 fresh alive nodes.
     * 5. Generates sing-box 1.14 config + hev-socks5-tunnel YAML & launches PulseVpnService.
     */
    suspend fun connectAutopilot(requestedNodeId: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            connectAutopilotLocked(requestedNodeId)
        }
    }

    private suspend fun connectAutopilotLocked(requestedNodeId: String?): Result<Unit> {
        if (VpnService.prepare(context) != null) {
            return Result.failure(IllegalStateException("NEED_VPN_PERMISSION"))
        }
        if (!singboxBin.exists()) {
            val msg = "Ядро libsingbox.so не найдено в APK"
            setError(msg)
            return Result.failure(IllegalStateException(msg))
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

        _status.value = _status.value.copy(state = ConnectionState.SCANNING, lastError = null)

        // 1. Auto-refresh stale or empty subscriptions
        if (settings.subAutoUpdateHours > 0) {
            val now = System.currentTimeMillis() / 1000
            val staleSec = settings.subAutoUpdateHours * 3600L
            val staleIds = db.listSubscriptions()
                .filter { it.enabled && it.autoUpdate && (it.nodeCount == 0 || it.lastUpdated == null || now - it.lastUpdated >= staleSec) }
                .map { it.id }
                .toSet()
            if (staleIds.isNotEmpty()) {
                pushLog("info", "subs", "Автопилот: обновление ${staleIds.size} подписок...")
                fetcher.refreshSubscriptions(staleIds)
            }
        }

        // 2. Download missing .srs rule-sets (via proxy if VPN already connected)
        if (settings.splitRoutingEnabled || settings.adblockEnabled) {
            val proxyPort = if (isConnected()) settings.mixedPort else null
            RuleSetManager.downloadMissing(
                rulesetsDir,
                includeRu = settings.splitRoutingEnabled && settings.routing.bypassRu,
                includeAdblock = settings.adblockEnabled,
                proxyPort = proxyPort
            )
        }

        var pool = selector.buildActivePool(settings)
        if (pool.isEmpty()) {
            _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
            return Result.failure(IllegalStateException("Нет доступных узлов. Добавьте подписки во вкладке «Серверы»."))
        }

        // 3. Instant-Connect + Background Progressive Scan if fewer than 5 fresh alive nodes
        val now = System.currentTimeMillis() / 1000
        val freshAlive = pool.count { it.alive && it.lastTested != null && now - it.lastTested < 45 * 60 }
        if (settings.autoSelectEnabled && requestedNodeId == null && freshAlive < 5 && !isConnected()) {
            pushLog("info", "selector", "Автопилот: быстрый подбор первого живого сервера (остальные досканируются в фоне)...")
            val quickReady = CompletableDeferred<Unit>()
            bgMaintenanceJob?.cancel()
            bgMaintenanceJob = scope.launch {
                try {
                    val result = selector.scanAllNodes(settings, onQuickReady = {
                        if (!quickReady.isCompleted) quickReady.complete(Unit)
                    })
                    lastBgScanAtSec = System.currentTimeMillis() / 1000
                    // Smart post-scan upgrade: if early pool was thin (< 10 live) and full scan found
                    // plenty of fresh fast servers, smoothly upgrade the active pool once!
                    if (isConnected() && !manualChoiceActive && result.aliveFound >= 12) {
                        val curAliveInPool = activePoolIds.mapNotNull { db.getNode(it) }.count { it.alive && !it.excluded }
                        val curLat = _status.value.activeNode?.latencyMs ?: 9999
                        val bestInDb = selector.buildActivePool(db.loadSettings()).firstOrNull { it.alive }
                        val muchFaster = bestInDb?.latencyMs != null && curLat - bestInDb.latencyMs >= 160
                        if (curAliveInPool < 10 || muchFaster) {
                            pushLog("info", "selector", "Автопилот: фоновый скан нашёл ${result.aliveFound} живых — обновляем пул до Топ-35...")
                            connectAutopilot(null)
                        }
                    }
                } finally {
                    if (!quickReady.isCompleted) quickReady.complete(Unit)
                }
            }
            // Wait only until the first fast batch finds live nodes (~6-10s), then connect immediately!
            quickReady.await()
            pool = selector.buildActivePool(settings)
        }

        val activeNode = if (requestedNodeId != null) {
            pool.firstOrNull { it.id == requestedNodeId } ?: db.getNode(requestedNodeId) ?: pool.first()
        } else {
            pool.first()
        }
        val rawPool = if (pool.any { it.id == activeNode.id }) pool else listOf(activeNode) + pool
        val finalPool = rawPool.filter {
            runCatching {
                SingBoxConfigGen.sanitizeAndValidateOutbound(org.json.JSONObject(it.singboxOutboundJson)) != null
            }.getOrDefault(false)
        }
        if (finalPool.isEmpty()) {
            _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
            return Result.failure(IllegalStateException("В пуле нет валидных узлов — обновите подписки"))
        }
        val safeActiveNode = finalPool.firstOrNull { it.id == activeNode.id } ?: finalPool.first()

        _status.value = _status.value.copy(
            state = ConnectionState.CONNECTING,
            activeNode = safeActiveNode,
            backupNodes = finalPool.filter { it.id != safeActiveNode.id }.take(3),
            poolCount = finalPool.size
        )

        val configJson = SingBoxConfigGen.generateMainConfig(
            settings = settings,
            poolNodes = finalPool,
            activeNodeId = safeActiveNode.id,
            rulesetsDir = rulesetsDir,
            runtimeDir = runtimeDir
        )
        _lastConfigJson.value = configJson
        File(runtimeDir, "config.json").writeText(configJson)
        File(runtimeDir, "tproxy.yml").writeText(SingBoxConfigGen.generateHevTunnelConfig(settings.mixedPort))

        activePoolIds = finalPool.map { it.id }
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
            putExtra(PulseVpnService.EXTRA_BLOCK_IPV6, settings.blockIpv6Leaks)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        return Result.success(Unit)
    }

    fun disconnect() {
        monitorJob?.cancel()
        monitorJob = null
        val intent = Intent(context, PulseVpnService::class.java).apply {
            action = PulseVpnService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
        onServiceDisconnected()
    }

    fun onServiceConnected() {
        val cur = _status.value
        _status.value = cur.copy(
            state = ConnectionState.CONNECTED,
            connectedSince = System.currentTimeMillis() / 1000,
            lastError = null
        )
        PulseTileService.requestTileUpdate(context)
        startMonitorLoop()
        triggerAutoIpCheck()
    }

    fun onServiceDisconnected(error: String? = null) {
        monitorJob?.cancel()
        monitorJob = null
        clashApi = null
        manualChoiceActive = false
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
        val api = clashApi ?: return@withContext Result.failure(IllegalStateException("VPN не подключен"))
        api.selectProxy(SingBoxConfigGen.PROXY_GROUP_TAG, node.id).onFailure { return@withContext Result.failure(it) }
        if (closeConnections) api.closeAllConnections()
        pushLog("info", "selector", "Переключено на ${node.name} (${node.protocol.label}, ${node.latencyMs ?: 0} ms)")
        val poolNodes = activePoolIds.mapNotNull { db.getNode(it) }
            .sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })
        val skippedCopy = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
        val nextBackups = poolNodes.filter { it.id != node.id && it.alive && !it.excluded && it.id !in skippedCopy }
            .ifEmpty { poolNodes.filter { it.id != node.id && it.alive && !it.excluded } }
            .take(3)
        _status.value = _status.value.copy(activeNode = node, backupNodes = nextBackups)
        PulseTileService.requestTileUpdate(context)
        PulseVpnService.notifyUpdate(context)
        triggerAutoIpCheck()
        Result.success(Unit)
    }

    suspend fun switchToNextBest(): Result<ProxyNode> = withContext(Dispatchers.IO) {
        val curId = _status.value.activeNode?.id
        val allPoolNodes = activePoolIds
            .mapNotNull { db.getNode(it) }
            .filter { !it.excluded }
            .sortedWith(compareByDescending<ProxyNode> { it.alive }.thenBy { it.score })

        if (allPoolNodes.size <= 1) {
            return@withContext Result.failure(IllegalStateException("Нет запасных узлов в пуле"))
        }

        // Remember skipped node so subsequent taps cycle through ALL nodes (#1 -> #2 -> #3 -> ... -> #N)
        // instead of bouncing back to #1!
        val next = synchronized(skippedNodeIds) {
            if (curId != null) skippedNodeIds.add(curId)
            val unvisitedAlive = allPoolNodes.filter { it.id != curId && it.alive && it.id !in skippedNodeIds }
            val unvisitedAny = if (unvisitedAlive.isNotEmpty()) unvisitedAlive else {
                allPoolNodes.filter { it.id != curId && it.id !in skippedNodeIds }
            }
            if (unvisitedAny.isNotEmpty()) {
                unvisitedAny.first()
            } else {
                // Completed a full round through the entire pool -> start fresh cycle!
                skippedNodeIds.clear()
                if (curId != null) skippedNodeIds.add(curId)
                allPoolNodes.firstOrNull { it.id != curId && it.alive }
                    ?: allPoolNodes.firstOrNull { it.id != curId }
            }
        } ?: return@withContext Result.failure(IllegalStateException("Нет запасных узлов в пуле"))

        manualChoiceActive = true
        hotSwitchNode(next, closeConnections = true).onFailure { return@withContext Result.failure(it) }
        Result.success(next)
    }

    suspend fun testActivePoolNow() {
        val api = clashApi ?: return
        val settings = db.loadSettings()
        val pool = selector.checkActivePool(settings, api, activePoolIds)
        refreshPoolSummary(pool)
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
            val pool = selector.checkActivePool(settings, api, activePoolIds)
            refreshPoolSummary(pool)
            val active = _status.value.activeNode ?: return@launch
            val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
            when (val dec = selector.decideSwitch(settings, active, pool, skippedSnap, manualChoiceActive)) {
                is AutoSelector.EvalDecision.Switch -> {
                    pushLog("info", "selector", dec.reason)
                    hotSwitchNode(dec.node, closeConnections = true)
                }
                is AutoSelector.EvalDecision.PoolExhausted -> {
                    if (settings.autoSelectEnabled) {
                        pushLog("warn", "selector", "Пул недоступен — автопереподключение...")
                        disconnect()
                        delay(600)
                        connectAutopilot(null)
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

            // Initial pool probe right after connecting so backup chips populate immediately
            delay(900)
            runCatching { testActivePoolNow() }

            while (isConnected()) {
                val settings = db.loadSettings()
                val intervalMs = settings.autoSelect.checkIntervalSecs.coerceIn(10, 300) * 1000L
                delay(intervalMs)
                if (!isConnected()) break

                // Battery saver: skip background pings & maintenance while screen is off
                if (settings.autoSelect.pauseOnScreenOff && !isScreenOn) continue

                val api = clashApi ?: continue
                val pool = runCatching { selector.checkActivePool(settings, api, activePoolIds) }.getOrNull() ?: continue
                refreshPoolSummary(pool)
                val active = _status.value.activeNode ?: continue
                val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
                when (val dec = selector.decideSwitch(settings, active, pool, skippedSnap, manualChoiceActive)) {
                    is AutoSelector.EvalDecision.Switch -> {
                        pushLog("info", "selector", dec.reason)
                        hotSwitchNode(dec.node, dec.closeConnections)
                    }
                    is AutoSelector.EvalDecision.PoolExhausted -> {
                        if (settings.autoSelectEnabled) {
                            pushLog("warn", "selector", "Все узлы пула недоступны — автоматический поиск новых...")
                            disconnect()
                            delay(600)
                            connectAutopilot(null)
                            break
                        }
                    }
                    AutoSelector.EvalDecision.Keep -> {}
                }

                // === 24/7 Autonomous Self-Healing Maintenance (zero-touch while connected) ===
                if (!settings.autoSelectEnabled || !isConnected()) continue
                val nowSec = System.currentTimeMillis() / 1000

                // 1) Scheduled background subscription refresh (uses proxy fallback, never drops VPN)
                if (settings.subAutoUpdateHours > 0) {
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
                                runCatching { fetcher.refreshSubscriptions(autoIds) }
                            }
                        }
                    }
                }

                // 2) Proactive background pool replenish when active pool drops to <= 5 live nodes
                //    OR scheduled refresh every 90 min while screen is on (scans outside TUN, zero interruption)
                val aliveInPool = pool.count { it.alive && !it.excluded }
                val lowPool = aliveInPool <= 5 && (nowSec - lastBgScanAtSec >= 15 * 60)
                val periodicDue = (nowSec - lastBgScanAtSec >= 90 * 60)
                if ((lowPool || periodicDue) && !selector.scanProgress.value.running) {
                    lastBgScanAtSec = nowSec
                    val reason = if (lowPool) "в пуле осталось мало живых ($aliveInPool)" else "плановое освежение базы"
                    bgMaintenanceJob?.cancel()
                    bgMaintenanceJob = scope.launch {
                        pushLog("info", "selector", "Автопилот 24/7: фоновый скан мимо VPN ($reason)...")
                        val scanRes = runCatching { selector.scanAllNodes(db.loadSettings()) }.getOrNull()
                        if (scanRes != null && isConnected() && !manualChoiceActive) {
                            val freshNow = activePoolIds.mapNotNull { db.getNode(it) }.count { it.alive && !it.excluded }
                            if (freshNow <= 2 && scanRes.aliveFound >= 6) {
                                pushLog("info", "selector", "Автопилот 24/7: пересобираем пул со свежими узлами (${scanRes.aliveFound} живых)...")
                                connectAutopilot(null)
                            }
                        }
                    }
                }

                // 3) If active pool is nearly dead (<= 2 live) AND DB already has fresh live nodes outside pool -> refresh pool!
                if (aliveInPool <= 2 && !manualChoiceActive) {
                    val curSet = activePoolIds.toSet()
                    val freshOutside = db.listNodes(onlyEnabledSubs = true).count {
                        it.alive && !it.excluded && it.id !in curSet && it.lastTested != null && (nowSec - it.lastTested < 60 * 60)
                    }
                    if (freshOutside >= 5) {
                        pushLog("info", "selector", "Автопилот 24/7: пул истощён ($aliveInPool живых), подгружаем свежий Топ-35...")
                        connectAutopilot(null)
                        break
                    }
                }
            }
        }
    }

    private fun refreshPoolSummary(pool: List<ProxyNode>) {
        val curId = _status.value.activeNode?.id
        val updatedActive = pool.firstOrNull { it.id == curId } ?: _status.value.activeNode
        val skippedSnap = synchronized(skippedNodeIds) { skippedNodeIds.toSet() }
        val backups = pool.filter { it.id != curId && it.alive && !it.excluded && it.id !in skippedSnap }
            .ifEmpty { pool.filter { it.id != curId && it.alive && !it.excluded } }
            .take(3)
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

    fun triggerAutoIpCheck() {
        ipCheckJob?.cancel()
        ipCheckJob = scope.launch {
            delay(1600)
            runMultiIpCheckNow()
        }
    }

    suspend fun runMultiIpCheckNow(): MultiIpCheckResult {
        val port = if (isConnected()) db.loadSettings().mixedPort else null
        val res = NetworkCheck.runMultiSiteCheck(port)
        _multiIpCheck.value = res
        return res
    }

    suspend fun getLiveConnections(): List<LiveConnection> = withContext(Dispatchers.IO) {
        clashApi?.getConnections()?.getOrNull()?.connections ?: emptyList()
    }

    fun exportProfileJson(includeSubs: Boolean): String {
        val settings = db.loadSettings().copy(selectedNodeId = null)
        val subs = if (includeSubs) {
            db.listSubscriptions().map { ExportedSub(it.name, it.url, it.enabled, it.autoUpdate) }
        } else emptyList()
        return jsonCodec.encodeToString(AndroidProfileBundle(settings = settings, subscriptions = subs))
    }

    suspend fun importProfileJson(raw: String, importSubs: Boolean): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val bundle = jsonCodec.decodeFromString<AndroidProfileBundle>(raw)
        val cur = db.loadSettings()
        db.saveSettings(bundle.settings.copy(clashApiSecret = cur.clashApiSecret))
        var added = 0
        var skipped = 0
        if (importSubs) {
            val newIds = mutableSetOf<String>()
            for (s in bundle.subscriptions) {
                if (db.findSubscriptionByUrl(s.url) != null) {
                    skipped++
                } else {
                    val created = db.addSubscription(s.name, s.url, s.enabled, s.autoUpdate)
                    newIds.add(created.id)
                    added++
                }
            }
            if (newIds.isNotEmpty()) fetcher.refreshSubscriptions(newIds)
        }
        added to skipped
    }
}
