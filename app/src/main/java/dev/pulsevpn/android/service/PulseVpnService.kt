package dev.pulsevpn.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.pulsevpn.android.BuildConfig
import dev.pulsevpn.android.MainActivity
import dev.pulsevpn.android.PulseApp
import dev.pulsevpn.android.R
import dev.pulsevpn.android.engine.SingBoxConfigGen
import dev.pulsevpn.android.model.ConnectionState
import dev.pulsevpn.android.util.SecurityUtils.writeTextAtomically
import hev.htproxy.TProxyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class PulseVpnService : VpnService() {

    companion object {
        const val ACTION_START = "dev.pulsevpn.android.START"
        const val ACTION_STOP = "dev.pulsevpn.android.STOP"
        const val ACTION_NEXT_NODE = "dev.pulsevpn.android.NEXT_NODE"
        const val ACTION_UPDATE_NOTIF = "dev.pulsevpn.android.UPDATE_NOTIF"
        const val ACTION_RELOAD_POOL = "dev.pulsevpn.android.RELOAD_POOL"
        const val EXTRA_EXCLUDED_PKGS = "excluded_pkgs"
        const val EXTRA_ALLOWED_PKGS = "allowed_pkgs"
        const val EXTRA_APP_TUNNEL_MODE = "app_tunnel_mode"
        const val EXTRA_APP_SPLIT_ENABLED = "app_split_enabled"
        private const val CHANNEL_ID = "pulsevpn_tunnel"
        private const val NOTIF_ID = 1001
        private const val NOTIF_THROTTLE_MS = 5000L

        fun notifyUpdate(context: Context) {
            runCatching {
                context.startService(Intent(context, PulseVpnService::class.java).apply {
                    action = ACTION_UPDATE_NOTIF
                })
            }
        }

        /**
         * Seamlessly reloads sing-box with a freshly rebuilt 250-node config.json while keeping
         * the existing foreground VPN service & Kill Switch active (works safely from background).
         */
        fun reloadPool(context: Context): Boolean = runCatching {
            context.startService(Intent(context, PulseVpnService::class.java).apply {
                action = ACTION_RELOAD_POOL
            })
            true
        }.getOrDefault(false)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var singboxProcess: Process? = null
    private var startJob: Job? = null
    private var watchdogJob: Job? = null
    private var statsJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiver: BroadcastReceiver? = null
    @Volatile private var stoppingByUser: Boolean = false
    @Volatile private var crashRestarts: Int = 0
    @Volatile private var lastNotifAtMs: Long = 0L
    @Volatile private var lastNotifSignature: String = ""
    @Volatile private var lastAppSplitEnabled: Boolean = true
    @Volatile private var lastAppTunnelMode: String = "BYPASS_SELECTED"
    @Volatile private var lastExcludedPkgs: List<String> = emptyList()
    @Volatile private var lastAllowedPkgs: List<String> = emptyList()

    private val controller get() = (application as PulseApp).controller

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stoppingByUser = true
                startJob?.cancel()
                stopVpnInternal(closeTun = true)
                controller.onServiceDisconnected()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_NEXT_NODE -> {
                scope.launch {
                    controller.switchToNextBest()
                    updateNotification(force = true)
                }
                return START_STICKY
            }
            ACTION_UPDATE_NOTIF -> {
                if (tunInterface != null) updateNotification(force = true)
                return START_STICKY
            }
            ACTION_RELOAD_POOL -> {
                if (tunInterface != null && !stoppingByUser) {
                    crashRestarts = 0
                    val prev = startJob
                    startJob = scope.launch {
                        prev?.cancel()
                        prev?.join()
                        startVpnInternal(
                            appSplitEnabled = lastAppSplitEnabled,
                            appTunnelMode = lastAppTunnelMode,
                            excludedPackages = lastExcludedPkgs,
                            allowedPackages = lastAllowedPkgs,
                            isRestart = true
                        )
                    }
                }
                return START_STICKY
            }
            ACTION_START -> {
                val excluded = intent.getStringArrayListExtra(EXTRA_EXCLUDED_PKGS) ?: arrayListOf()
                val allowed = intent.getStringArrayListExtra(EXTRA_ALLOWED_PKGS) ?: arrayListOf()
                val mode = intent.getStringExtra(EXTRA_APP_TUNNEL_MODE) ?: "BYPASS_SELECTED"
                val appSplit = intent.getBooleanExtra(EXTRA_APP_SPLIT_ENABLED, true)
                lastAppSplitEnabled = appSplit
                lastAppTunnelMode = mode
                lastExcludedPkgs = excluded
                lastAllowedPkgs = allowed
                stoppingByUser = false
                crashRestarts = 0
                startForegroundCompat(buildNotification("Подключение...", ""))
                val prev = startJob
                startJob = scope.launch {
                    prev?.cancel()
                    prev?.join()
                    startVpnInternal(appSplit, mode, excluded, allowed, isRestart = false)
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startVpnInternal(
        appSplitEnabled: Boolean,
        appTunnelMode: String,
        excludedPackages: List<String>,
        allowedPackages: List<String>,
        isRestart: Boolean = false
    ) {
        if (!isRestart) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
        // Keep existing TUN open during restart/reconnect so traffic never leaks in clear (make-before-break)
        teardownKernelOnly(closeTun = false)

        val runtimeDir = controller.runtimeDir
        val singboxBin = controller.singboxBin
        val configFile = File(runtimeDir, "config.json")
        val tproxyFile = File(runtimeDir, "tproxy.yml")

        if (!singboxBin.exists() || !configFile.exists()) {
            handleStartupFailure("Не найден libsingbox.so или config.json", keepKillSwitch = isRestart)
            return
        }

        // 1. Validate config in debug builds only (outbound sanitizer already enforces schema;
        // skipping extra sing-box process in release saves 150-400 ms on every connect)
        if (BuildConfig.DEBUG) {
            val checkOk = runCatching {
                val p = ProcessBuilder(singboxBin.absolutePath, "check", "-c", configFile.absolutePath)
                    .directory(runtimeDir)
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader().readText()
                val code = p.waitFor()
                if (code != 0) controller.pushLog("error", "sing-box", out)
                code == 0
            }.getOrDefault(false)

            if (!checkOk) {
                handleStartupFailure("Ошибка проверки конфига sing-box (см. Логи)", keepKillSwitch = isRestart)
                return
            }
        }

        // 2. Establish Android TUN interface BEFORE starting processes (excluding our own app prevents loops!)
        // Always capture BOTH IPv4 and IPv6 routes + DNS into TUN so Android NEVER leaks IPv6/DNS
        // directly to the mobile carrier (sing-box cleanly rejects ::/0 & AAAA when blockIpv6Leaks is enabled).
        val builder = Builder()
            .setSession("PulseVPN")
            .setMtu(8500)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2")
            .addAddress("fdfe:dcba:9876::1", 126)
            .addRoute("::", 0)
            .addDnsServer("fdfe:dcba:9876::2")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val cm = getSystemService(ConnectivityManager::class.java)
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
                builder.setMetered(isMetered)
            }
        }

        val effectiveAllowed = allowedPackages.filter { it.isNotBlank() && it != packageName }
        if (appSplitEnabled && appTunnelMode == "ONLY_SELECTED" && effectiveAllowed.isNotEmpty()) {
            // Whitelist-to-VPN mode: ONLY selected apps go through TUN (PulseVPN itself is excluded implicitly)
            for (pkg in effectiveAllowed) {
                runCatching { builder.addAllowedApplication(pkg) }
            }
            controller.pushLog("info", "vpn", "Split-туннель приложений: только выбранные (${effectiveAllowed.size})")
        } else {
            // Default / Bypass mode: exclude PulseVPN itself + all whitelisted RU/bank apps so they bypass VPN
            runCatching { builder.addDisallowedApplication(packageName) }
            if (appSplitEnabled) {
                var bypassed = 0
                for (pkg in excludedPackages) {
                    if (pkg.isNotBlank() && pkg != packageName) {
                        runCatching {
                            builder.addDisallowedApplication(pkg)
                            bypassed++
                        }
                    }
                }
                if (bypassed > 0) {
                    controller.pushLog("info", "vpn", "Split-туннель приложений: напрямую без VPN ($bypassed прил.)")
                }
            }
        }

        val oldTun = tunInterface
        val newTun = builder.establish()
        if (newTun == null) {
            handleStartupFailure("Android не выдал разрешение на VPN", keepKillSwitch = false)
            return
        }
        tunInterface = newTun
        if (oldTun != null && oldTun !== newTun) {
            runCatching { oldTun.close() }
        }

        // 3. Start libsingbox.so (with automatic self-healing if a single outbound fails sing-box init)
        val api = controller.clashApi
        val badOutboundRegex = Regex("""initialize outbound\[(\d+)\]""")
        var proc: Process? = null
        var ready = false

        for (healAttempt in 0 until 6) {
            if (stoppingByUser) return
            val startedProc = runCatching {
                ProcessBuilder(singboxBin.absolutePath, "run", "-c", configFile.absolutePath)
                    .directory(runtimeDir)
                    .redirectErrorStream(true)
                    .start()
            }.getOrElse {
                handleStartupFailure("Не удалось запустить sing-box: ${it.message}", keepKillSwitch = isRestart)
                return
            }
            singboxProcess = startedProc
            val startupLines = java.util.Collections.synchronizedList(mutableListOf<String>())

            // Stream logs from sing-box
            scope.launch {
                runCatching {
                    BufferedReader(InputStreamReader(startedProc.inputStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (startupLines.size < 40) startupLines.add(line)
                            // Suppress normal RFC 7235 407 challenge probe from local OkHttp proxyAuthenticator
                            val isLocal407Challenge = line.contains("from 127.0.0.1:") &&
                                line.contains("no Proxy-Authorization header")
                            if (!isLocal407Challenge) {
                                val lvl = when {
                                    line.contains("ERROR") || line.contains("FATAL") -> "error"
                                    line.contains("WARN") -> "warn"
                                    else -> "info"
                                }
                                controller.pushLog(lvl, "sing-box", line)
                                if (lvl == "error") {
                                    controller.onSingBoxLogLine(line)
                                }
                            }
                            line = reader.readLine()
                        }
                    }
                }
            }

            // Wait up to 3s for Clash API in fast 50ms steps, aborting immediately if sing-box exits
            for (i in 0 until 60) {
                if (stoppingByUser || !startedProc.isAlive) break
                if (api?.isReady() == true) {
                    ready = true
                    break
                }
                delay(50)
            }
            if (ready) {
                proc = startedProc
                break
            }

            // If sing-box died immediately due to a single bad outbound[N], strip it & retry seamlessly!
            delay(40)
            runCatching { startedProc.destroyForcibly() }
            val match = synchronized(startupLines) {
                startupLines.firstNotNullOfOrNull { badOutboundRegex.find(it) }
            }
            val badIdx = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (badIdx != null && healAttempt < 5) {
                val healed = runCatching {
                    SingBoxConfigGen.removeOutboundAtIndex(configFile.readText(Charsets.UTF_8), badIdx)
                }.getOrNull()
                if (healed != null) {
                    configFile.writeTextAtomically(healed.first)
                    controller.activePoolIds = controller.activePoolIds.filter { it != healed.second }
                    controller.pushLog("warn", "vpn", "Автоисправление конфига: исключён проблемный узел ${healed.second} (#$badIdx)")
                    continue
                }
            }
            break
        }

        if (!ready || proc == null) {
            handleStartupFailure("sing-box не ответил по Clash API", keepKillSwitch = isRestart)
            return
        }

        // 4. Start hev-socks5-tunnel bridging Android tunFd -> sing-box 127.0.0.1:mixedPort
        val started = runCatching {
            TProxyService.TProxyStartService(tproxyFile.absolutePath, newTun.fd)
        }.getOrDefault(false)

        if (!started) {
            handleStartupFailure("Не удалось запустить hev-socks5-tunnel", keepKillSwitch = isRestart)
            return
        }

        controller.pushLog("info", "vpn", "TUN-интерфейс поднят (sing-box + hev-socks5-tunnel)")
        controller.onServiceConnected()
        startProcessWatchdog(proc, singboxBin, configFile, appSplitEnabled, appTunnelMode, excludedPackages, allowedPackages)
        registerWatchers()
        startStatsLoop()
        updateNotification(force = true)
    }

    private fun handleStartupFailure(reason: String, keepKillSwitch: Boolean) {
        if (keepKillSwitch && tunInterface != null) {
            // Kill Switch: keep TUN alive (blackholing traffic) so real IP never leaks
            teardownKernelOnly(closeTun = false)
            controller.onKernelLost("$reason (Kill Switch активен)")
            updateNotification(force = true)
        } else {
            stopVpnInternal(closeTun = true)
            controller.onServiceDisconnected(reason)
            stopSelf()
        }
    }

    private fun startProcessWatchdog(
        proc: Process,
        singboxBin: File,
        configFile: File,
        appSplitEnabled: Boolean,
        appTunnelMode: String,
        excludedPackages: List<String>,
        allowedPackages: List<String>
    ) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (stoppingByUser || singboxProcess !== proc || tunInterface == null) return@launch
            controller.pushLog("error", "watchdog", "sing-box неожиданно завершился (код $exitCode)")
            if (crashRestarts < 2 && singboxBin.exists() && configFile.exists()) {
                crashRestarts++
                controller.pushLog("warn", "watchdog", "Автоперезапуск ядра (попытка $crashRestarts/2)...")
                delay(700)
                if (!stoppingByUser) {
                    // Launch restart in startJob (sibling coroutine under scope) so watchdog never self-cancels
                    startJob = scope.launch {
                        startVpnInternal(
                            appSplitEnabled = appSplitEnabled,
                            appTunnelMode = appTunnelMode,
                            excludedPackages = excludedPackages,
                            allowedPackages = allowedPackages,
                            isRestart = true
                        )
                    }
                }
            } else {
                // Kill Switch: do NOT close TUN on unexpected kernel death! Traffic stays blackholed
                // until user explicitly disconnects or reconnects.
                teardownKernelOnly(closeTun = false)
                controller.onKernelLost("Ядро sing-box остановилось (код $exitCode). Kill Switch блокирует трафик.")
                updateNotification(force = true)
            }
        }
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = scope.launch {
            var prevTx = 0L
            var prevRx = 0L
            while (isActive && tunInterface != null) {
                delay(1500)
                val stats = runCatching { TProxyService.TProxyGetStats() }.getOrNull()
                if (stats != null && stats.size >= 4) {
                    // TProxyGetStats returns [tx_packets, tx_bytes, rx_packets, rx_bytes]
                    val txBytes = stats[1]
                    val rxBytes = stats[3]
                    val upBps = if (prevTx > 0) ((txBytes - prevTx).coerceAtLeast(0) * 1000 / 1500) else 0L
                    val downBps = if (prevRx > 0) ((rxBytes - prevRx).coerceAtLeast(0) * 1000 / 1500) else 0L
                    prevTx = txBytes
                    prevRx = rxBytes
                    controller.updateTraffic(upBps, downBps, txBytes, rxBytes)
                    if (controller.isScreenOn) {
                        updateNotification(force = false)
                    }
                }
            }
        }
    }

    private fun registerWatchers() {
        unregisterWatchers()
        // Screen ON/OFF receiver for battery-friendly auto-select
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> controller.isScreenOn = false
                    Intent.ACTION_SCREEN_ON -> {
                        controller.isScreenOn = true
                        controller.onNetworkChangedOrScreenWake()
                    }
                }
            }
        }
        screenReceiver = rec
        ContextCompat.registerReceiver(this, rec, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        // Wi-Fi <-> Cellular network change watcher + underlying network handover
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val firstCallback = AtomicBoolean(true)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
                if (firstCallback.compareAndSet(true, false)) {
                    return
                }
                controller.onNetworkChangedOrScreenWake(clearCooldowns = true)
            }

            override fun onLost(network: Network) {
                runCatching { setUnderlyingNetworks(null) }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterWatchers() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        networkCallback?.let {
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        }
        networkCallback = null
    }

    private fun teardownKernelOnly(closeTun: Boolean) {
        statsJob?.cancel()
        statsJob = null
        unregisterWatchers()
        runCatching {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        }
        runCatching { singboxProcess?.destroyForcibly() }
        singboxProcess = null
        if (closeTun) {
            runCatching { tunInterface?.close() }
            tunInterface = null
        }
    }

    private fun stopVpnInternal(closeTun: Boolean = true) {
        watchdogJob?.cancel()
        watchdogJob = null
        teardownKernelOnly(closeTun = closeTun)
    }

    override fun onRevoke() {
        stoppingByUser = true
        startJob?.cancel()
        stopVpnInternal(closeTun = true)
        controller.onServiceDisconnected("VPN остановлен системой")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stoppingByUser = true
        startJob?.cancel()
        stopVpnInternal(closeTun = true)
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "PulseVPN Туннель", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(force: Boolean = false) {
        val st = controller.status.value
        val (title, text) = if (st.state == ConnectionState.ERROR) {
            "PulseVPN · Kill Switch активен" to (st.lastError ?: "Ядро остановлено, трафик заблокирован")
        } else {
            val node = st.activeNode
            val t = if (node != null) {
                val ms = node.latencyMs?.let { " · $it ms" } ?: ""
                "${node.name}$ms"
            } else {
                "PulseVPN активен"
            }
            t to "↓ ${fmtBytes(st.downBps)}/s  ·  ↑ ${fmtBytes(st.upBps)}/s"
        }

        val now = System.currentTimeMillis()
        val sig = "$title|$text"
        if (!force && (now - lastNotifAtMs < NOTIF_THROTTLE_MS || sig == lastNotifSignature)) {
            return
        }
        lastNotifAtMs = now
        lastNotifSignature = sig

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(title, text))
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nextIntent = PendingIntent.getService(
            this, 1, Intent(this, PulseVpnService::class.java).apply { action = ACTION_NEXT_NODE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, PulseVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_pulse)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Следующий узел", nextIntent)
            .addAction(0, "Отключить", stopIntent)
            .build()
    }

    private fun fmtBytes(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.2f MB", kb / 1024.0)
    }
}
