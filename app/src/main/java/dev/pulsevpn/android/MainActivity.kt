package dev.pulsevpn.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pulsevpn.android.model.AccentTheme
import dev.pulsevpn.android.model.ConnectionState
import dev.pulsevpn.android.ui.PulseViewModel
import dev.pulsevpn.android.ui.components.BottomTab
import dev.pulsevpn.android.ui.components.FloatingBottomNavBar
import dev.pulsevpn.android.ui.components.LiquidGlassBackdrop
import dev.pulsevpn.android.ui.screens.HomeScreen
import dev.pulsevpn.android.ui.screens.LogsScreen
import dev.pulsevpn.android.ui.screens.RoutingScreen
import dev.pulsevpn.android.ui.screens.ServersScreen
import dev.pulsevpn.android.ui.screens.SettingsScreen
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.PulseVpnTheme

class MainActivity : ComponentActivity() {

    private val vm: PulseViewModel by viewModels()

    private var pendingVpnNodeId: String? = null
    private var pendingExportIncludeSubs: Boolean = false
    private var pendingImportIncludeSubs: Boolean = false

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            vm.connect(pendingVpnNodeId)
        } else {
            vm.showToast("Нужно разрешение Android на VPN-подключение", isError = true)
        }
        pendingVpnNodeId = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional on Android 13+ */ }

    private val exportProfileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val json = vm.controller.exportProfileJson(pendingExportIncludeSubs)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            }
        }.onSuccess {
            vm.showToast("Профиль сохранён")
        }.onFailure {
            vm.showToast("Ошибка сохранения: ${it.message}", isError = true)
        }
    }

    private val importProfileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.openInputStream(uri)?.use { inp ->
                inp.bufferedReader(Charsets.UTF_8).readText()
            } ?: error("Пустой файл")
        }.onSuccess { raw ->
            vm.importProfile(raw, pendingImportIncludeSubs)
        }.onFailure {
            vm.showToast("Не удалось прочитать файл: ${it.message}", isError = true)
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            vm.importFromClipboardOrQr(contents)
        }
    }

    private fun launchQrScanner() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Наведите камеру на QR-код подписки или ключа")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrScanLauncher.launch(opts)
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            vm.showToast("Не удалось открыть ссылку", isError = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        vm.onNeedVpnPermission = { nodeId ->
            pendingVpnNodeId = nodeId
            val intent = VpnService.prepare(this)
            if (intent != null) {
                vpnConsentLauncher.launch(intent)
            } else {
                vm.connect(nodeId)
            }
        }

        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            val status by vm.engineStatus.collectAsStateWithLifecycle()
            val subscriptions by vm.subscriptions.collectAsStateWithLifecycle()
            val nodes by vm.nodes.collectAsStateWithLifecycle()
            val scanProgress by vm.scanProgress.collectAsStateWithLifecycle()
            val multiIp by vm.multiIpCheck.collectAsStateWithLifecycle()
            val serviceReport by vm.serviceReport.collectAsStateWithLifecycle()
            val installedApps by vm.installedApps.collectAsStateWithLifecycle()
            val liveConnections by vm.liveConnections.collectAsStateWithLifecycle()
            val logs by vm.logs.collectAsStateWithLifecycle()
            val rulesetStatus by vm.rulesetStatus.collectAsStateWithLifecycle()
            val busyAction by vm.busyAction.collectAsStateWithLifecycle()
            val toast by vm.toast.collectAsStateWithLifecycle()
            val lastConfigJson by vm.lastConfigJson.collectAsStateWithLifecycle()
            val updateInfo by vm.updateInfo.collectAsStateWithLifecycle()
            val speedHistory by vm.speedHistory.collectAsStateWithLifecycle()

            val accentTheme = AccentTheme.fromId(settings.accentColor)
            var selectedTab by rememberSaveable { mutableStateOf(BottomTab.HOME) }
            val tabStateHolder = rememberSaveableStateHolder()

            LaunchedEffect(settings.darkTheme) {
                val style = if (settings.darkTheme) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }

            PulseVpnTheme(darkTheme = settings.darkTheme, accentTheme = accentTheme) {
                val p = LocalPulsePalette.current
                LiquidGlassBackdrop {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                    ) {
                        Crossfade(
                            targetState = selectedTab,
                            animationSpec = tween(220),
                            label = "tabCrossfade"
                        ) { tab ->
                            tabStateHolder.SaveableStateProvider(tab.name) {
                                when (tab) {
                                    BottomTab.HOME -> HomeScreen(
                                        settings = settings,
                                        status = status,
                                        speedHistory = speedHistory,
                                        subscriptions = subscriptions,
                                        nodes = nodes,
                                        scanProgress = scanProgress,
                                        multiIp = multiIp,
                                        serviceReport = serviceReport,
                                        busyAction = busyAction,
                                        onConnect = { vm.connect(null) },
                                        onDisconnect = { vm.disconnect() },
                                        onSelectNode = { vm.selectNode(it) },
                                        onSwitchNext = { vm.switchNextBest() },
                                        onTogglePin = { vm.togglePin(it) },
                                        onToggleAutoSelect = { enabled ->
                                            vm.updateSettings(false) { it.copy(autoSelectEnabled = enabled) }
                                        },
                                        onToggleSplit = { enabled ->
                                            vm.updateSettings(true) { it.copy(splitRoutingEnabled = enabled) }
                                        },
                                        onToggleAdblock = { enabled ->
                                            vm.updateSettings(true) { it.copy(adblockEnabled = enabled) }
                                        },
                                        onRefreshSubs = { vm.refreshSubscriptions() },
                                        onScanOrTestPool = { vm.scanAllOrTestPool() },
                                        onCheckIp = { vm.checkIpNow() },
                                        onToggleTheme = { vm.toggleDarkTheme() },
                                        onSelectAccent = { vm.setAccent(it) },
                                        onCopyToast = { vm.showToast(it) }
                                    )

                                    BottomTab.SERVERS -> ServersScreen(
                                        subscriptions = subscriptions,
                                        nodes = nodes,
                                        activeNodeId = status.activeNode?.id,
                                        scanProgress = scanProgress,
                                        busyAction = busyAction,
                                        onAddSubscription = { name, url -> vm.addSubscription(name, url) },
                                        onAddBulk = { urls -> vm.addSubscriptionsBulk(urls) },
                                        onImportFromText = { text -> vm.importFromClipboardOrQr(text) },
                                        onScanQr = { launchQrScanner() },
                                        onToggleSubscription = { id, en -> vm.toggleSubscription(id, en) },
                                        onRenameSubscription = { id, name -> vm.renameSubscription(id, name) },
                                        onScanSubscription = { id -> vm.scanSubscription(id) },
                                        onDeleteSubscription = { id -> vm.deleteSubscription(id) },
                                        onRefreshSubscriptions = { ids -> vm.refreshSubscriptions(ids) },
                                        onScanAll = { vm.scanAllNodes() },
                                        onCancelScan = { vm.cancelScan() },
                                        onDeleteDeadNodes = { vm.deleteDeadNodes() },
                                        onSelectNode = { id -> vm.selectNode(id) },
                                        onTogglePin = { node -> vm.togglePin(node) },
                                        onToggleExclude = { node -> vm.toggleExclude(node) },
                                        onToast = { msg -> vm.showToast(msg) }
                                    )

                                    BottomTab.ROUTING -> RoutingScreen(
                                        settings = settings,
                                        installedApps = installedApps,
                                        rulesetStatus = rulesetStatus,
                                        busyAction = busyAction,
                                        onSaveSettings = { block -> vm.updateSettings(true, block) },
                                        onUpdateRulesets = { vm.updateRulesets() },
                                        onAutoDetectRuApps = { vm.autoDetectRuAppsNow() },
                                        onToggleAppPackage = { appInfo, checked -> vm.toggleAppTunnelPackage(appInfo, checked) }
                                    )

                                    BottomTab.LOGS -> LogsScreen(
                                        isConnected = status.state == ConnectionState.CONNECTED || status.state == ConnectionState.RECONNECTING,
                                        connections = liveConnections,
                                        logs = logs,
                                        onRefreshConnections = { vm.refreshLiveConnections() },
                                        onCloseAllConnections = { vm.closeAllConnections() },
                                        onClearLogs = { vm.controller.clearLogs() },
                                        onToast = { msg -> vm.showToast(msg) }
                                    )

                                    BottomTab.SETTINGS -> SettingsScreen(
                                        settings = settings,
                                        lastConfigJson = lastConfigJson,
                                        updateInfo = updateInfo,
                                        busyAction = busyAction,
                                        defaultDeviceHwid = vm.defaultDeviceHwid,
                                        deviceLabel = vm.deviceLabel,
                                        onUpdateSettings = { reconnect, block -> vm.updateSettings(reconnect, block) },
                                        onSelectAccent = { vm.setAccent(it) },
                                        onToggleDarkTheme = { vm.toggleDarkTheme() },
                                        onResetCooldowns = { vm.resetCooldowns() },
                                        onExportProfile = { inc ->
                                            pendingExportIncludeSubs = inc
                                            exportProfileLauncher.launch("pulsevpn-android-profile.json")
                                        },
                                        onImportProfile = { inc ->
                                            pendingImportIncludeSubs = inc
                                            importProfileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                        },
                                        onCheckUpdates = { vm.checkUpdates() },
                                        onOpenUrl = { url -> openExternalUrl(url) },
                                        onToast = { msg -> vm.showToast(msg) }
                                    )
                                }
                            }
                        }

                        // Floating Bottom Navigation Bar
                        Box(modifier = Modifier.align(Alignment.BottomCenter)) {
                            FloatingBottomNavBar(
                                selected = selectedTab,
                                onSelect = { selectedTab = it }
                            )
                        }

                        // Floating Liquid Glass Toast
                        AnimatedVisibility(
                            visible = toast != null,
                            enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                            exit = fadeOut(tween(180)) + slideOutVertically { -it / 2 },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 56.dp, start = 20.dp, end = 20.dp)
                        ) {
                            val current = toast
                            if (current != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(p.cardStrong)
                                        .border(
                                            1.dp,
                                            if (current.second) p.danger.copy(alpha = 0.6f) else p.accentBorder,
                                            CircleShape
                                        )
                                        .padding(horizontal = 16.dp, vertical = 9.dp)
                                ) {
                                    Text(
                                        text = current.first,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (current.second) p.danger else p.textPrimary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
