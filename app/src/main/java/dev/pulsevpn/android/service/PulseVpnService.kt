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
import dev.pulsevpn.android.MainActivity
import dev.pulsevpn.android.PulseApp
import dev.pulsevpn.android.R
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

class PulseVpnService : VpnService() {

    companion object {
        const val ACTION_START = "dev.pulsevpn.android.START"
        const val ACTION_STOP = "dev.pulsevpn.android.STOP"
        const val ACTION_NEXT_NODE = "dev.pulsevpn.android.NEXT_NODE"
        const val ACTION_UPDATE_NOTIF = "dev.pulsevpn.android.UPDATE_NOTIF"
        const val EXTRA_EXCLUDED_PKGS = "excluded_pkgs"
        const val EXTRA_ALLOWED_PKGS = "allowed_pkgs"
        const val EXTRA_APP_TUNNEL_MODE = "app_tunnel_mode"
        const val EXTRA_APP_SPLIT_ENABLED = "app_split_enabled"
        const val EXTRA_BLOCK_IPV6 = "block_ipv6"
        private const val CHANNEL_ID = "pulsevpn_tunnel"
        private const val NOTIF_ID = 1001

        fun notifyUpdate(context: Context) {
            runCatching {
                context.startService(Intent(context, PulseVpnService::class.java).apply {
                    action = ACTION_UPDATE_NOTIF
                })
            }
        }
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
                stopVpnInternal()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_NEXT_NODE -> {
                scope.launch {
                    controller.switchToNextBest()
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_UPDATE_NOTIF -> {
                if (tunInterface != null) updateNotification()
                return START_STICKY
            }
            ACTION_START -> {
                val excluded = intent.getStringArrayListExtra(EXTRA_EXCLUDED_PKGS) ?: arrayListOf()
                val allowed = intent.getStringArrayListExtra(EXTRA_ALLOWED_PKGS) ?: arrayListOf()
                val mode = intent.getStringExtra(EXTRA_APP_TUNNEL_MODE) ?: "BYPASS_SELECTED"
                val appSplit = intent.getBooleanExtra(EXTRA_APP_SPLIT_ENABLED, true)
                val blockIpv6 = intent.getBooleanExtra(EXTRA_BLOCK_IPV6, true)
                stoppingByUser = false
                crashRestarts = 0
                startForegroundCompat(buildNotification("Подключение...", ""))
                val prev = startJob
                startJob = scope.launch {
                    prev?.cancel()
                    prev?.join()
                    startVpnInternal(appSplit, mode, excluded, allowed, blockIpv6)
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
        blockIpv6: Boolean
    ) {
        stopVpnInternal()

        val runtimeDir = controller.runtimeDir
        val singboxBin = controller.singboxBin
        val configFile = File(runtimeDir, "config.json")
        val tproxyFile = File(runtimeDir, "tproxy.yml")

        if (!singboxBin.exists() || !configFile.exists()) {
            controller.onServiceDisconnected("Не найден libsingbox.so или config.json")
            stopSelf()
            return
        }

        // 1. Validate config first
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
            controller.onServiceDisconnected("Ошибка проверки конфига sing-box (см. Логи)")
            stopSelf()
            return
        }

        // 2. Establish Android TUN interface BEFORE starting processes (excluding our own app prevents loops!)
        // Always capture BOTH IPv4 and IPv6 routes + DNS into TUN so Android NEVER leaks IPv6/DNS
        // directly to the mobile carrier when blockIpv6 is enabled (sing-box cleanly rejects ::/0 & AAAA).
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
            runCatching { builder.setMetered(false) }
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

        val tun = builder.establish()
        if (tun == null) {
            controller.onServiceDisconnected("Android не выдал разрешение на VPN")
            stopSelf()
            return
        }
        tunInterface = tun

        // 3. Start libsingbox.so
        val proc = runCatching {
            ProcessBuilder(singboxBin.absolutePath, "run", "-c", configFile.absolutePath)
                .directory(runtimeDir)
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            controller.onServiceDisconnected("Не удалось запустить sing-box: ${it.message}")
            stopVpnInternal()
            stopSelf()
            return
        }
        singboxProcess = proc

        // Stream logs from sing-box
        scope.launch {
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val lvl = when {
                            line.contains("ERROR") || line.contains("FATAL") -> "error"
                            line.contains("WARN") -> "warn"
                            else -> "info"
                        }
                        controller.pushLog(lvl, "sing-box", line)
                        line = reader.readLine()
                    }
                }
            }
        }

        // Wait up to 6s for Clash API
        val api = controller.clashApi
        var ready = false
        repeat(30) {
            if (!ready && api?.isReady() == true) ready = true
            if (!ready) delay(200)
        }
        if (!ready) {
            controller.onServiceDisconnected("sing-box не ответил по Clash API")
            stopVpnInternal()
            stopSelf()
            return
        }

        // 4. Start hev-socks5-tunnel bridging Android tunFd -> sing-box 127.0.0.1:mixedPort
        val started = runCatching {
            TProxyService.TProxyStartService(tproxyFile.absolutePath, tun.fd)
        }.getOrDefault(false)

        if (!started) {
            controller.onServiceDisconnected("Не удалось запустить hev-socks5-tunnel")
            stopVpnInternal()
            stopSelf()
            return
        }

        controller.pushLog("info", "vpn", "TUN-интерфейс поднят (sing-box + hev-socks5-tunnel)")
        controller.onServiceConnected()
        startProcessWatchdog(proc, singboxBin, configFile, runtimeDir, appSplitEnabled, appTunnelMode, excludedPackages, allowedPackages, blockIpv6)
        registerWatchers()
        startStatsLoop()
        updateNotification()
    }

    private fun startProcessWatchdog(
        proc: Process,
        singboxBin: File,
        configFile: File,
        runtimeDir: File,
        appSplitEnabled: Boolean,
        appTunnelMode: String,
        excludedPackages: List<String>,
        allowedPackages: List<String>,
        blockIpv6: Boolean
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
                    startVpnInternal(appSplitEnabled, appTunnelMode, excludedPackages, allowedPackages, blockIpv6)
                }
            } else {
                stopVpnInternal()
                controller.onServiceDisconnected("Ядро sing-box остановилось (код $exitCode)")
                stopSelf()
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
                        updateNotification()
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

        // Wi-Fi <-> Cellular network change watcher
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        var firstCallback = true
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (firstCallback) {
                    firstCallback = false
                    return
                }
                controller.onNetworkChangedOrScreenWake(clearCooldowns = true)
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

    private fun stopVpnInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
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
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    override fun onRevoke() {
        stoppingByUser = true
        stopVpnInternal()
        controller.onServiceDisconnected("VPN остановлен системой")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stoppingByUser = true
        stopVpnInternal()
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

    private fun updateNotification() {
        val st = controller.status.value
        val node = st.activeNode
        val title = if (node != null) {
            val ms = node.latencyMs?.let { " · $it ms" } ?: ""
            "${node.name}$ms"
        } else {
            "PulseVPN активен"
        }
        val text = "↓ ${fmtBytes(st.downBps)}/s  ·  ↑ ${fmtBytes(st.upBps)}/s"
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
        if (kb < 1024) return String.format("%.1f KB", kb)
        return String.format("%.2f MB", kb / 1024.0)
    }
}
