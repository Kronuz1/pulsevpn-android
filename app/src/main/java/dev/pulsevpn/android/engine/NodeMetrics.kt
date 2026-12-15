package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.util.SecurityUtils
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

data class NodeStats(
    val nodeId: String,
    val p50: Int,
    val p90: Int,
    val lossRate: Float,
    val attempts: Int
) {
    val jitterP90: Int get() = (p90 - p50).coerceAtLeast(0)
    val successRate: Float get() = (1f - lossRate).coerceIn(0f, 1f)
}

/**
 * In-memory ring-buffer metrics per node:
 * - Last 7 latency samples (for robust p50 and p90 tail latency)
 * - Last 10 probe outcomes (for honest lossRate instead of unstable multiplicative EMA)
 */
class NodeMetricsStore {
    companion object {
        const val LATENCY_WINDOW = 7
        const val OUTCOME_WINDOW = 10

        fun computeScore(s: NodeStats, bwBonus: Float = 0f): Float =
            s.p50 + 1.5f * (s.p90 - s.p50).coerceAtLeast(0) + 700f * s.lossRate.coerceIn(0f, 1f) + bwBonus

        fun statsFromSamples(nodeId: String, latencies: List<Int>, outcomes: List<Boolean>): NodeStats {
            val total = outcomes.size
            val failures = outcomes.count { !it }
            val lossRate = if (total == 0) 0f else failures.toFloat() / total.toFloat()
            val sorted = latencies.sorted()
            val p50 = if (sorted.isEmpty()) 9999 else sorted[sorted.size / 2]
            val p90 = if (sorted.isEmpty()) {
                9999
            } else {
                val idx = ceil(sorted.size * 0.9).toInt().coerceIn(1, sorted.size) - 1
                sorted[idx]
            }
            return NodeStats(nodeId, p50, p90, lossRate, total)
        }

        fun fromNode(node: ProxyNode): NodeStats {
            val p50 = node.p50Ms ?: node.latencyMs ?: 9999
            val p90 = node.p90Ms ?: (p50 + (node.jitterMs ?: 0))
            val loss = if (node.lossRate > 0f || node.p50Ms != null) {
                node.lossRate.coerceIn(0f, 1f)
            } else {
                (1f - node.successRate).coerceIn(0f, 1f)
            }
            val attempts = if (node.lastTested != null) 1 else 0
            return NodeStats(node.id, p50, p90, loss, attempts)
        }
    }

    private class Window {
        val latencies = ArrayDeque<Int>(LATENCY_WINDOW)
        val outcomes = ArrayDeque<Boolean>(OUTCOME_WINDOW)
    }

    private val windows = ConcurrentHashMap<String, Window>()

    fun record(nodeId: String, ok: Boolean, latencyMs: Int?): NodeStats {
        val w = windows.computeIfAbsent(nodeId) { Window() }
        synchronized(w) {
            if (w.outcomes.size >= OUTCOME_WINDOW) w.outcomes.removeFirst()
            w.outcomes.addLast(ok)
            if (ok && latencyMs != null && latencyMs > 0) {
                if (w.latencies.size >= LATENCY_WINDOW) w.latencies.removeFirst()
                w.latencies.addLast(latencyMs)
            }
            return statsFromSamples(nodeId, w.latencies.toList(), w.outcomes.toList())
        }
    }

    fun getOrFallback(node: ProxyNode): NodeStats {
        val w = windows[node.id] ?: return fromNode(node)
        synchronized(w) {
            if (w.outcomes.isEmpty()) return fromNode(node)
            return statsFromSamples(node.id, w.latencies.toList(), w.outcomes.toList())
        }
    }

    fun clear() {
        windows.clear()
    }
}

sealed class UpgradeDecision {
    data class Keep(val reason: String) : UpgradeDecision()
    data class Defer(val reason: String, val delaySec: Int) : UpgradeDecision()
    data class Switch(val nodeId: String, val closeConnections: Boolean, val reason: String) : UpgradeDecision()
}

object UpgradePolicy {
    const val DEFAULT_COOLDOWN_SEC = 90L
    const val DEFAULT_UPGRADE_THRESHOLD = 100f
    const val DEFAULT_CONFIRMATIONS = 2
    const val DEFAULT_MAX_LOSS_DELTA = 0.05f
    const val SEVERE_LATENCY_MS = 900
    const val SEVERE_LOSS_RATE = 0.30f

    fun isSeverelyDegraded(stats: NodeStats): Boolean =
        stats.lossRate >= SEVERE_LOSS_RATE || stats.p50 >= SEVERE_LATENCY_MS

    fun shouldUpgrade(
        active: NodeStats,
        best: NodeStats,
        nowSec: Long,
        lastSwitchAtSec: Long,
        manualChoice: Boolean,
        activeUdp: Boolean,
        confirmCount: Int,
        upgradeThreshold: Float = DEFAULT_UPGRADE_THRESHOLD,
        cooldownSec: Long = DEFAULT_COOLDOWN_SEC,
        requiredConfirms: Int = DEFAULT_CONFIRMATIONS,
        maxLossDelta: Float = DEFAULT_MAX_LOSS_DELTA
    ): UpgradeDecision {
        if (best.nodeId == active.nodeId) return UpgradeDecision.Keep("уже на лучшем узле")
        if (manualChoice) return UpgradeDecision.Keep("ручной выбор")

        val activeDegraded = isSeverelyDegraded(active)
        val bestHealthy = best.lossRate < 0.15f && best.p50 < 500
        if (activeDegraded && bestHealthy) {
            return UpgradeDecision.Switch(
                nodeId = best.nodeId,
                closeConnections = active.lossRate >= SEVERE_LOSS_RATE,
                reason = "Деградация активного (p50=${active.p50}мс, loss=${(active.lossRate * 100).toInt()}%) → ${best.nodeId} (p50=${best.p50}мс)"
            )
        }

        if (lastSwitchAtSec > 0L && nowSec - lastSwitchAtSec < cooldownSec) {
            return UpgradeDecision.Keep("cooldown переключений (${nowSec - lastSwitchAtSec}/${cooldownSec}с)")
        }
        if (activeUdp) return UpgradeDecision.Defer("активный UDP (звонок/игры)", 60)

        val activeScore = NodeMetricsStore.computeScore(active)
        val bestScore = NodeMetricsStore.computeScore(best)
        val gain = activeScore - bestScore
        if (gain < upgradeThreshold) return UpgradeDecision.Keep("выгода мала (+${gain.toInt()})")
        if (confirmCount < requiredConfirms) {
            return UpgradeDecision.Keep("ждём подтверждения $confirmCount/$requiredConfirms")
        }
        if (best.lossRate > active.lossRate + maxLossDelta) {
            return UpgradeDecision.Keep("у кандидата хуже потери")
        }
        return UpgradeDecision.Switch(
            nodeId = best.nodeId,
            closeConnections = false,
            reason = "Автовыбор: кандидат стабильно лучше (+${gain.toInt()} очков, p50=${best.p50}мс)"
        )
    }
}

class RollingFileLogger(
    private val logDir: File,
    private val fileName: String = "pulse.log",
    private val maxBytes: Long = 2L * 1024 * 1024
) {
    private val lock = Any()
    private val file: File get() = File(logDir, fileName)
    private val rotated: File get() = File(logDir, "$fileName.1")

    fun append(tsSec: Long, level: String, source: String, message: String) {
        synchronized(lock) {
            runCatching {
                logDir.mkdirs()
                val f = file
                if (f.exists() && f.length() >= maxBytes) {
                    rotated.delete()
                    f.renameTo(rotated)
                }
                val safe = SecurityUtils.redactText(message).replace('\n', ' ')
                f.appendText("$tsSec [$level/$source] $safe\n", Charsets.UTF_8)
            }
        }
    }

    fun readTail(maxLines: Int = 400): String = synchronized(lock) {
        runCatching {
            val f = file
            if (!f.exists()) return@runCatching ""
            f.readLines(Charsets.UTF_8).takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }
}

class ProbeRecorder(
    private val logDir: File,
    private val maxBytes: Long = 1L * 1024 * 1024
) {
    private val lock = Any()
    @Volatile var enabled: Boolean = true

    fun record(nodeId: String, url: String, ok: Boolean, ms: Int?, layer: String) {
        if (!enabled) return
        synchronized(lock) {
            runCatching {
                logDir.mkdirs()
                val f = File(logDir, "probe_trace.jsonl")
                if (f.exists() && f.length() >= maxBytes) {
                    val prev = File(logDir, "probe_trace.jsonl.1")
                    prev.delete()
                    f.renameTo(prev)
                }
                val safeUrl = SecurityUtils.redactUrl(url).replace("\"", "\\\"")
                val safeId = nodeId.replace("\"", "\\\"")
                f.appendText(
                    """{"t":${System.currentTimeMillis() / 1000},"n":"$safeId","u":"$safeUrl","ok":$ok,"ms":${ms ?: -1},"l":"$layer"}""" + "\n",
                    Charsets.UTF_8
                )
            }
        }
    }
}
