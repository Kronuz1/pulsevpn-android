package dev.pulsevpn.android.model

import kotlinx.serialization.Serializable

@Serializable
enum class Protocol(val wire: String, val label: String) {
    VLESS("vless", "VLESS"),
    HYSTERIA2("hysteria2", "HY2"),
    VMESS("vmess", "VMess"),
    TROJAN("trojan", "Trojan"),
    SHADOWSOCKS("shadowsocks", "SS"),
    TUIC("tuic", "TUIC");

    companion object {
        fun fromWire(s: String): Protocol = when (s.lowercase()) {
            "vless" -> VLESS
            "hysteria2", "hy2" -> HYSTERIA2
            "vmess" -> VMESS
            "trojan" -> TROJAN
            "shadowsocks", "ss" -> SHADOWSOCKS
            "tuic" -> TUIC
            else -> VLESS
        }
    }
}

@Serializable
enum class RoutingMode { RULE, GLOBAL, DIRECT }

@Serializable
enum class AppTunnelMode { BYPASS_SELECTED, ONLY_SELECTED }

@Serializable
enum class DnsMode { FAKEIP, REALIP }

@Serializable
enum class AccentTheme(val id: String, val label: String) {
    MONO("mono", "Монохром"),
    MINT("mint", "Мята"),
    ICE("ice", "Лёд"),
    IRIS("iris", "Аметист"),
    AMBER("amber", "Янтарь"),
    CORAL("coral", "Коралл");

    companion object {
        fun fromId(id: String): AccentTheme = entries.find { it.id == id } ?: MONO
    }
}

@Serializable
enum class ConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR
}

@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val autoUpdate: Boolean = true,
    val lastUpdated: Long? = null,
    val nodeCount: Int = 0,
    val aliveCount: Int = 0,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireAt: Long? = null,
    val lastError: String? = null
)

@Serializable
data class ProxyNode(
    val id: String,
    val subscriptionId: String,
    val subscriptionName: String,
    val name: String,
    val protocol: Protocol,
    val server: String,
    val port: Int,
    val countryCode: String? = null,
    val singboxOutboundJson: String,
    val pinned: Boolean = false,
    val excluded: Boolean = false,
    val alive: Boolean = false,
    val latencyMs: Int? = null,
    val jitterMs: Int? = null,
    val p50Ms: Int? = null,
    val p90Ms: Int? = null,
    val lossRate: Float = 0f,
    val successRate: Float = 0f,
    val score: Float = 99999f,
    val failStreak: Int = 0,
    val cooldownUntil: Long? = null,
    val lastTested: Long? = null
)

@Serializable
data class AutoSelectSettings(
    val poolSize: Int = 35,
    val candidatePoolSize: Int = 400,
    val testUrl: String = "https://api.telegram.org/",
    val secondaryTestUrl: String = "https://www.youtube.com/generate_204",
    val checkIntervalSecs: Int = 30,
    val hysteresisMs: Int = 80,
    val hysteresisStreak: Int = 3,
    val failoverThreshold: Int = 2,
    val cooldownMins: Int = 10,
    val pauseOnScreenOff: Boolean = true,
    val serviceCheckEnabled: Boolean = true,
    val requiredServices: List<String> = listOf("telegram", "youtube", "tiktok"),
    val preferredCountries: List<String> = emptyList(),
    val excludedCountries: List<String> = emptyList(),
    val excludedKeywords: List<String> = listOf(
        "expire", "traffic", "reset", "remaining",
        "истекает", "осталось", "трафик", "баланс",
        "резервный доступ", "банки", "yt✕", "tg✕", "yt✗", "tg✗"
    )
)

@Serializable
data class RoutingSettings(
    val bypassRu: Boolean = true,
    val directDomains: List<String> = emptyList(),
    val proxyDomains: List<String> = emptyList(),
    val appSplitEnabled: Boolean = true,
    val appTunnelMode: AppTunnelMode = AppTunnelMode.BYPASS_SELECTED,
    val autoDetectRuApps: Boolean = true,
    val excludedPackages: List<String> = emptyList(),
    val allowedPackages: List<String> = emptyList(),
    val userIgnoredAutoPackages: List<String> = emptyList(),
    val presets: Map<String, String> = mapOf(
        "youtube" to "proxy",
        "telegram" to "proxy",
        "discord" to "proxy",
        "ai_services" to "proxy",
        "ru_banks" to "direct"
    )
)

@Serializable
data class AppSettings(
    val autoSelectEnabled: Boolean = true,
    val splitRoutingEnabled: Boolean = true,
    val routingMode: RoutingMode = RoutingMode.RULE,
    val dnsMode: DnsMode = DnsMode.FAKEIP,
    val directDns: String = "77.88.8.8",
    val remoteDns: String = "https://1.1.1.1/dns-query",
    val blockIpv6Leaks: Boolean = true,
    val adblockEnabled: Boolean = false,
    val mixedPort: Int = 10808,
    val clashApiPort: Int = 19090,
    val clashApiSecret: String = "pulse-android-secret",
    val localProxyPassword: String = "",
    val subAutoUpdateHours: Int = 6,
    val sendDeviceHwid: Boolean = true,
    val customHwid: String = "",
    val darkTheme: Boolean = true,
    val accentColor: String = "mono",
    val selectedNodeId: String? = null,
    val autoSelect: AutoSelectSettings = AutoSelectSettings(),
    val routing: RoutingSettings = RoutingSettings()
) {
    fun sanitized(): AppSettings {
        val safeMixedPort = mixedPort.coerceIn(1024, 65535)
        val safeClashPort = clashApiPort.coerceIn(1024, 65535).let {
            if (it == safeMixedPort) (if (it < 65535) it + 1 else it - 1) else it
        }
        val safeTestUrl = autoSelect.testUrl.trim().takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: "https://api.telegram.org/"
        val safeSecondaryUrl = autoSelect.secondaryTestUrl.trim().takeIf {
            it.isEmpty() || it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: "https://www.youtube.com/generate_204"

        return copy(
            mixedPort = safeMixedPort,
            clashApiPort = safeClashPort,
            subAutoUpdateHours = subAutoUpdateHours.coerceIn(0, 720),
            customHwid = customHwid.trim()
                .filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }
                .take(36),
            autoSelect = autoSelect.copy(
                poolSize = autoSelect.poolSize.coerceIn(5, 50),
                candidatePoolSize = autoSelect.candidatePoolSize.coerceIn(50, 400),
                testUrl = safeTestUrl,
                secondaryTestUrl = safeSecondaryUrl,
                checkIntervalSecs = autoSelect.checkIntervalSecs.coerceIn(10, 300),
                hysteresisMs = autoSelect.hysteresisMs.coerceIn(10, 2000),
                hysteresisStreak = autoSelect.hysteresisStreak.coerceIn(1, 10),
                failoverThreshold = autoSelect.failoverThreshold.coerceIn(1, 10),
                cooldownMins = autoSelect.cooldownMins.coerceIn(1, 120)
            )
        )
    }
}

data class LocalProxyConfig(
    val port: Int,
    val username: String = "pulse",
    val password: String = ""
)

sealed class ConnectError(override val message: String) : Exception(message) {
    data object NeedsPermission : ConnectError("NEED_VPN_PERMISSION")
    data object NoNodes : ConnectError("Нет доступных узлов. Добавьте подписки во вкладке «Серверы».")
    data object NoValidNodes : ConnectError("В пуле нет валидных узлов — обновите подписки")
    data class CoreMissing(val path: String) : ConnectError("Ядро libsingbox.so не найдено в APK")
    data class ForegroundNotAllowed(val detail: String? = null) :
        ConnectError("Android не разрешил запустить VPN-сервис из фона")
}

data class EngineStatus(
    val state: ConnectionState = ConnectionState.DISCONNECTED,
    val connectedSince: Long? = null,
    val activeNode: ProxyNode? = null,
    val backupNodes: List<ProxyNode> = emptyList(),
    val poolCount: Int = 0,
    val avgPoolLatencyMs: Int? = null,
    val upBps: Long = 0,
    val downBps: Long = 0,
    val totalUp: Long = 0,
    val totalDown: Long = 0,
    val lastError: String? = null
)

data class ScanProgress(
    val running: Boolean = false,
    val phase: String = "Готово",
    val tested: Int = 0,
    val total: Int = 0,
    val aliveFound: Int = 0
)

data class SiteCheckItem(
    val site: String,
    val kind: String, // "geoip" | "ping"
    val ok: Boolean,
    val ip: String? = null,
    val country: String? = null,
    val countryCode: String? = null,
    val city: String? = null,
    val isp: String? = null,
    val latencyMs: Int? = null,
    val error: String? = null
)

data class DnsLeakInfo(
    val ok: Boolean,
    val resolverIp: String? = null,
    val resolverGeo: String? = null,
    val leakSuspected: Boolean = false,
    val error: String? = null
)

data class ServiceProbeResult(
    val serviceId: String,
    val label: String,
    val ok: Boolean,
    val latencyMs: Int? = null,
    val httpCode: Int? = null
)

data class NodeServiceReport(
    val nodeId: String,
    val results: List<ServiceProbeResult>,
    val checkedAtSec: Long
) {
    val allOk: Boolean get() = results.isNotEmpty() && results.all { it.ok }
    val passedCount: Int get() = results.count { it.ok }
    val failedLabels: List<String> get() = results.filter { !it.ok }.map { it.label }
    val avgLatencyMs: Int?
        get() {
            val lats = results.filter { it.ok }.mapNotNull { it.latencyMs }
            return if (lats.isEmpty()) null else lats.sum() / lats.size
        }
}

data class MultiIpCheckResult(
    val primaryIp: String? = null,
    val primaryCountry: String? = null,
    val primaryCountryCode: String? = null,
    val primaryCity: String? = null,
    val primaryIsp: String? = null,
    val avgLatencyMs: Int? = null,
    val viaProxy: Boolean = false,
    val checkedAt: Long = System.currentTimeMillis() / 1000,
    val sites: List<SiteCheckItem> = emptyList(),
    val dnsLeak: DnsLeakInfo? = null
)

data class LiveConnection(
    val id: String,
    val host: String,
    val destinationPort: String,
    val network: String,
    val rule: String,
    val isDirect: Boolean,
    val upload: Long,
    val download: Long
)

data class LogEntry(
    val timestamp: Long,
    val level: String,
    val source: String,
    val message: String
)

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val ruCategory: String? = null
)

@Serializable
data class ExportedSub(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val autoUpdate: Boolean = true
)

@Serializable
data class AndroidProfileBundle(
    val version: Int = 1,
    val exportedAt: Long = System.currentTimeMillis() / 1000,
    val settings: AppSettings,
    val subscriptions: List<ExportedSub> = emptyList()
)
