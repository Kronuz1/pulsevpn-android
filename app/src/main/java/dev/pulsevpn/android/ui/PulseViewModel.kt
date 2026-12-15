package dev.pulsevpn.android.ui

import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pulsevpn.android.PulseApp
import dev.pulsevpn.android.data.RuAppDetector
import dev.pulsevpn.android.engine.RuleSetManager
import dev.pulsevpn.android.engine.UpdateChecker
import dev.pulsevpn.android.engine.UpdateInfo
import dev.pulsevpn.android.model.AccentTheme
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.AppTunnelMode
import dev.pulsevpn.android.model.ConnectError
import dev.pulsevpn.android.model.InstalledAppInfo
import dev.pulsevpn.android.model.LiveConnection
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.Subscription
import dev.pulsevpn.android.util.DeviceIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PulseViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as PulseApp
    val controller = app.controller
    val db = app.db
    val fetcher = app.fetcher

    private val _settings = MutableStateFlow(db.loadSettings())
    val settings: StateFlow<AppSettings> = _settings

    private val _subscriptions = MutableStateFlow<List<Subscription>>(emptyList())
    val subscriptions: StateFlow<List<Subscription>> = _subscriptions

    private val _nodes = MutableStateFlow<List<ProxyNode>>(emptyList())
    val nodes: StateFlow<List<ProxyNode>> = _nodes

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps

    private val _liveConnections = MutableStateFlow<List<LiveConnection>>(emptyList())
    val liveConnections: StateFlow<List<LiveConnection>> = _liveConnections

    private val _rulesetStatus = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val rulesetStatus: StateFlow<Map<String, Boolean>> = _rulesetStatus

    private val _busyAction = MutableStateFlow<String?>(null)
    val busyAction: StateFlow<String?> = _busyAction

    private val _toast = MutableStateFlow<Pair<String, Boolean>?>(null)
    val toast: StateFlow<Pair<String, Boolean>?> = _toast

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo

    val engineStatus = controller.status
    val scanProgress = controller.selector.scanProgress
    val multiIpCheck = controller.multiIpCheck
    val serviceReport = controller.serviceReport
    val logs = controller.logs
    val lastConfigJson = controller.lastConfigJson
    val speedHistory = controller.speedHistory
    val defaultDeviceHwid: String by lazy { DeviceIdentity.resolveDefaultHwid(app, db) }
    val deviceLabel: String by lazy { "Android ${DeviceIdentity.currentOsVersion()} · ${DeviceIdentity.currentDeviceModel()}" }

    var onNeedVpnPermission: ((pendingNodeId: String?) -> Unit)? = null
    private var appSplitReconnectJob: Job? = null

    init {
        reloadAll()
        loadInstalledApps()
        // Auto-refresh nodes/subs whenever background scan completes
        viewModelScope.launch {
            var wasRunning = false
            scanProgress.collect { p ->
                if (wasRunning && !p.running) {
                    reloadAll()
                }
                wasRunning = p.running
            }
        }
    }

    fun showToast(message: String, isError: Boolean = false) {
        _toast.value = message to isError
        viewModelScope.launch {
            delay(3200)
            if (_toast.value?.first == message) _toast.value = null
        }
    }

    fun reloadAll() {
        viewModelScope.launch(Dispatchers.IO) {
            _settings.value = db.loadSettings()
            _subscriptions.value = db.listSubscriptions()
            _nodes.value = db.listNodes(onlyEnabledSubs = true)
            _rulesetStatus.value = RuleSetManager.statusMap(controller.rulesetsDir)
        }
    }

    private fun loadInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val pm = app.packageManager
            val apps = runCatching {
                pm.getInstalledApplications(0)
                    .filter { it.packageName != app.packageName }
                    .map { info ->
                        val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val label = pm.getApplicationLabel(info)?.toString()?.ifEmpty { info.packageName } ?: info.packageName
                        val ruCat = RuAppDetector.detectCategory(info.packageName, label, isSys)
                        InstalledAppInfo(
                            packageName = info.packageName,
                            label = label,
                            isSystem = isSys,
                            ruCategory = ruCat
                        )
                    }
                    .sortedWith(
                        compareBy<InstalledAppInfo> { it.isSystem }
                            .thenByDescending { it.ruCategory != null }
                            .thenBy { it.label.lowercase() }
                    )
            }.getOrDefault(emptyList())
            _installedApps.value = apps

            // Auto-populate Russian/bank whitelist on startup if enabled
            val cur = db.loadSettings()
            if (cur.routing.autoDetectRuApps) {
                val ignored = cur.routing.userIgnoredAutoPackages.toSet()
                val detectedPkgs = apps
                    .filter { it.ruCategory != null && it.packageName !in ignored }
                    .map { it.packageName }
                val merged = LinkedHashSet(cur.routing.excludedPackages)
                val beforeSize = merged.size
                merged.addAll(detectedPkgs)
                if (merged.size > beforeSize) {
                    val updated = cur.copy(routing = cur.routing.copy(excludedPackages = merged.toList()))
                    db.saveSettings(updated)
                    _settings.value = updated
                    controller.pushLog(
                        "info",
                        "routing",
                        "Автоопределение РФ-приложений: добавлено +${merged.size - beforeSize} (всего ${merged.size})"
                    )
                }
            }
        }
    }

    fun autoDetectRuAppsNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val apps = _installedApps.value
            val detected = apps.filter { it.ruCategory != null }.map { it.packageName }
            val cur = db.loadSettings()
            val merged = LinkedHashSet(cur.routing.excludedPackages)
            val before = merged.size
            merged.addAll(detected)
            val added = merged.size - before
            val next = cur.copy(
                routing = cur.routing.copy(
                    appSplitEnabled = true,
                    appTunnelMode = AppTunnelMode.BYPASS_SELECTED,
                    autoDetectRuApps = true,
                    excludedPackages = merged.toList(),
                    userIgnoredAutoPackages = emptyList()
                )
            )
            db.saveSettings(next)
            _settings.value = next
            withContext(Dispatchers.Main) {
                showToast("РФ-приложений найдено: ${detected.size} (добавлено +$added)")
            }
            if (controller.isConnected() && added > 0) {
                controller.connectAutopilot(next.selectedNodeId)
            }
        }
    }

    fun toggleAppTunnelPackage(appInfo: InstalledAppInfo, checked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = db.loadSettings()
            val next = if (cur.routing.appTunnelMode == AppTunnelMode.BYPASS_SELECTED) {
                val excl = cur.routing.excludedPackages.toMutableList()
                val ignored = cur.routing.userIgnoredAutoPackages.toMutableList()
                if (checked) {
                    if (appInfo.packageName !in excl) excl.add(appInfo.packageName)
                    ignored.remove(appInfo.packageName)
                } else {
                    excl.remove(appInfo.packageName)
                    if (appInfo.ruCategory != null && appInfo.packageName !in ignored) {
                        ignored.add(appInfo.packageName)
                    }
                }
                cur.copy(routing = cur.routing.copy(excludedPackages = excl, userIgnoredAutoPackages = ignored))
            } else {
                val allow = cur.routing.allowedPackages.toMutableList()
                if (checked) {
                    if (appInfo.packageName !in allow) allow.add(appInfo.packageName)
                } else {
                    allow.remove(appInfo.packageName)
                }
                cur.copy(routing = cur.routing.copy(allowedPackages = allow))
            }
            db.saveSettings(next)
            _settings.value = next

            // Debounced reconnect if VPN is active so user can tick several apps without interrupting each tap
            if (controller.isConnected()) {
                appSplitReconnectJob?.cancel()
                appSplitReconnectJob = viewModelScope.launch(Dispatchers.IO) {
                    delay(1300)
                    if (controller.isConnected()) {
                        controller.connectAutopilot(db.loadSettings().selectedNodeId)
                    }
                }
            }
        }
    }

    fun updateSettings(reconnectIfActive: Boolean = false, transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch(Dispatchers.IO) {
            val next = transform(db.loadSettings())
            db.saveSettings(next)
            _settings.value = next
            if (reconnectIfActive && controller.isConnected()) {
                controller.connectAutopilot(next.selectedNodeId)
            }
        }
    }

    fun setAccent(theme: AccentTheme) {
        updateSettings(false) { it.copy(accentColor = theme.id) }
    }

    fun toggleDarkTheme() {
        updateSettings(false) { it.copy(darkTheme = !it.darkTheme) }
    }

    fun connect(nodeId: String? = null) {
        viewModelScope.launch {
            _busyAction.value = "connect"
            val res = controller.connectAutopilot(nodeId)
            _busyAction.value = null
            res.onFailure { err ->
                if (err is ConnectError.NeedsPermission || err.message == "NEED_VPN_PERMISSION") {
                    onNeedVpnPermission?.invoke(nodeId)
                } else {
                    showToast(err.message ?: "Ошибка подключения", isError = true)
                }
            }
            reloadAll()
        }
    }

    fun disconnect() {
        controller.disconnect()
    }

    fun selectNode(nodeId: String) {
        viewModelScope.launch {
            _busyAction.value = "connect"
            val res = controller.selectNode(nodeId)
            _busyAction.value = null
            res.onFailure { err ->
                if (err is ConnectError.NeedsPermission || err.message == "NEED_VPN_PERMISSION") {
                    onNeedVpnPermission?.invoke(nodeId)
                } else {
                    showToast(err.message ?: "Ошибка переключения", isError = true)
                }
            }
            reloadAll()
        }
    }

    fun switchNextBest() {
        viewModelScope.launch {
            _busyAction.value = "next"
            val res = controller.switchToNextBest()
            _busyAction.value = null
            res.onSuccess { showToast("Переключено на ${it.name}") }
                .onFailure { showToast(it.message ?: "Нет запасных узлов", isError = true) }
        }
    }

    fun togglePin(node: ProxyNode) {
        viewModelScope.launch(Dispatchers.IO) {
            db.setNodeFlags(node.id, pinned = !node.pinned)
            reloadAll()
        }
    }

    fun toggleExclude(node: ProxyNode) {
        viewModelScope.launch(Dispatchers.IO) {
            db.setNodeFlags(node.id, excluded = !node.excluded)
            reloadAll()
        }
    }

    fun addSubscription(name: String, url: String) {
        viewModelScope.launch {
            _busyAction.value = "subs"
            val res = fetcher.addSingle(name, url)
            _busyAction.value = null
            res.onSuccess { showToast("Добавлено: ${it.name}") }
                .onFailure { showToast(it.message ?: "Ошибка добавления", isError = true) }
            reloadAll()
        }
    }

    fun addSubscriptionsBulk(urls: List<String>) {
        viewModelScope.launch {
            _busyAction.value = "subs"
            val summary = fetcher.addBulk(urls)
            _busyAction.value = null
            showToast(
                "Добавлено: ${summary.added}, дублей: ${summary.skippedDuplicates}" +
                    if (summary.failed > 0) ", ошибок: ${summary.failed}" else "",
                isError = summary.added == 0 && summary.failed > 0
            )
            reloadAll()
        }
    }

    fun toggleSubscription(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            db.updateSubscriptionMeta(id, enabled = enabled)
            reloadAll()
        }
    }

    fun deleteSubscription(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteSubscription(id)
            reloadAll()
            withContext(Dispatchers.Main) { showToast("Подписка удалена") }
        }
    }

    fun renameSubscription(id: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.updateSubscriptionMeta(id, name = clean)
            reloadAll()
            withContext(Dispatchers.Main) { showToast("Переименовано: $clean") }
        }
    }

    fun deleteDeadNodes() {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = db.deleteDeadNodes()
            reloadAll()
            withContext(Dispatchers.Main) {
                if (removed > 0) showToast("Удалено мёртвых узлов: $removed")
                else showToast("Мёртвых узлов нет")
            }
        }
    }

    fun resetCooldowns() {
        viewModelScope.launch(Dispatchers.IO) {
            val cleared = db.clearAllCooldowns()
            reloadAll()
            withContext(Dispatchers.Main) {
                if (cleared > 0) showToast("Сброшен cooldown у $cleared узлов")
                else showToast("Нет узлов в cooldown")
            }
        }
    }

    fun refreshSubscriptions(ids: Set<String>? = null) {
        viewModelScope.launch {
            _busyAction.value = "subs"
            val res = fetcher.refreshSubscriptions(ids)
            _busyAction.value = null
            showToast(
                "Обновлено: ${res.updated}, узлов: ${res.uniqueNodes}" +
                    if (res.failed > 0) " (ошибок: ${res.failed})" else "",
                isError = res.updated == 0 && res.failed > 0
            )
            reloadAll()
        }
    }

    fun scanAllOrTestPool() {
        viewModelScope.launch {
            _busyAction.value = "scan"
            if (controller.isConnected()) {
                controller.testActivePoolNow()
                showToast("Пул проверен")
            } else {
                val res = controller.selector.scanAllNodes(db.loadSettings())
                showToast("Найдено ${res.aliveFound} живых из ${res.total}")
            }
            _busyAction.value = null
            reloadAll()
        }
    }

    fun scanAllNodes() {
        viewModelScope.launch {
            _busyAction.value = "scan"
            val res = controller.selector.scanAllNodes(db.loadSettings())
            _busyAction.value = null
            showToast(res.phase)
            reloadAll()
        }
    }

    fun scanSubscription(subId: String) {
        viewModelScope.launch {
            _busyAction.value = "scan"
            val res = controller.selector.scanAllNodes(db.loadSettings(), onlySubId = subId)
            _busyAction.value = null
            showToast(res.phase)
            reloadAll()
        }
    }

    fun cancelScan() {
        controller.selector.cancelScan()
        showToast("Остановка сканирования...")
    }

    fun checkIpNow() {
        viewModelScope.launch {
            _busyAction.value = "ip"
            val res = controller.runMultiIpCheckNow()
            _busyAction.value = null
            if (res.primaryIp != null) {
                showToast("${res.primaryIp} (${res.primaryCountry ?: "?"})")
            } else {
                showToast("Сервисы проверки не ответили", isError = true)
            }
        }
    }

    fun updateRulesets() {
        viewModelScope.launch {
            _busyAction.value = "rulesets"
            val s = db.loadSettings()
            val cnt = RuleSetManager.updateAll(controller.rulesetsDir, s.adblockEnabled, proxy = controller.currentLocalProxy(s))
            _busyAction.value = null
            _rulesetStatus.value = RuleSetManager.statusMap(controller.rulesetsDir)
            showToast("Обновлено .srs баз: $cnt")
        }
    }

    fun refreshLiveConnections() {
        viewModelScope.launch {
            _liveConnections.value = controller.getLiveConnections()
        }
    }

    fun closeAllConnections() {
        viewModelScope.launch(Dispatchers.IO) {
            controller.clashApi?.closeAllConnections()
            delay(300)
            _liveConnections.value = controller.getLiveConnections()
        }
    }

    fun importProfile(rawJson: String, includeSubs: Boolean) {
        viewModelScope.launch {
            runCatching { controller.importProfileJson(rawJson, includeSubs) }
                .onSuccess { (added, skipped) ->
                    reloadAll()
                    showToast("Профиль импортирован (подписок +$added, дублей $skipped)")
                }
                .onFailure { showToast("Ошибка импорта: ${it.message}", isError = true) }
        }
    }

    fun importFromClipboardOrQr(raw: String) {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) {
            showToast("Буфер обмена пуст", isError = true)
            return
        }
        val lines = cleaned.lines()
            .map { it.trim() }
            .filter { line ->
                line.startsWith("http://", true) ||
                    line.startsWith("https://", true) ||
                    line.startsWith("vless://", true) ||
                    line.startsWith("hy2://", true) ||
                    line.startsWith("hysteria2://", true) ||
                    line.startsWith("vmess://", true) ||
                    line.startsWith("trojan://", true) ||
                    line.startsWith("ss://", true) ||
                    line.startsWith("tuic://", true)
            }
        when {
            lines.size > 1 -> addSubscriptionsBulk(lines)
            lines.size == 1 -> addSubscription("", lines.first())
            else -> showToast("Не найдено ссылок подписок или ключей (vless/hy2/vmess/trojan/ss/tuic)", isError = true)
        }
    }

    fun checkUpdates() {
        viewModelScope.launch {
            _busyAction.value = "update"
            val res = UpdateChecker.checkLatest(controller.currentLocalProxy())
            _busyAction.value = null
            res.onSuccess { info ->
                _updateInfo.value = info
                if (info.hasUpdate) {
                    showToast("Доступна новая версия v${info.latestVersion}!")
                } else {
                    showToast("Установлена последняя версия (v${info.currentVersion})")
                }
            }.onFailure { err ->
                showToast("Ошибка проверки: ${err.message}", isError = true)
            }
        }
    }
}
