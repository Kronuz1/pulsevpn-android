package dev.pulsevpn.android.ui.screens

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pulsevpn.android.model.AccentTheme
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.ConnectionState
import dev.pulsevpn.android.model.EngineStatus
import dev.pulsevpn.android.model.MultiIpCheckResult
import dev.pulsevpn.android.model.NodeServiceReport
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.ScanProgress
import dev.pulsevpn.android.model.Subscription
import dev.pulsevpn.android.ui.components.CountryBadge
import dev.pulsevpn.android.ui.components.GlassCard
import dev.pulsevpn.android.ui.components.GlassHeroCard
import dev.pulsevpn.android.ui.components.GlassToggle
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.accentSwatchColor
import dev.pulsevpn.android.ui.theme.formatBytes
import dev.pulsevpn.android.ui.theme.formatDuration
import dev.pulsevpn.android.ui.theme.formatSpeed
import dev.pulsevpn.android.ui.theme.latencyColor
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    settings: AppSettings,
    status: EngineStatus,
    speedHistory: List<Long>,
    subscriptions: List<Subscription>,
    nodes: List<ProxyNode>,
    scanProgress: ScanProgress,
    multiIp: MultiIpCheckResult?,
    serviceReport: NodeServiceReport? = null,
    busyAction: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectNode: (String) -> Unit,
    onSwitchNext: () -> Unit,
    onTogglePin: (ProxyNode) -> Unit,
    onToggleAutoSelect: (Boolean) -> Unit,
    onToggleSplit: (Boolean) -> Unit,
    onToggleAdblock: (Boolean) -> Unit,
    onRefreshSubs: () -> Unit,
    onScanOrTestPool: () -> Unit,
    onCheckIp: () -> Unit,
    onToggleTheme: () -> Unit,
    onSelectAccent: (AccentTheme) -> Unit,
    onCopyToast: (String) -> Unit
) {
    val p = LocalPulsePalette.current
    val clipboard = LocalClipboardManager.current
    val isConnected = status.state == ConnectionState.CONNECTED
    val isBusyConnect = status.state == ConnectionState.CONNECTING ||
        status.state == ConnectionState.SCANNING ||
        status.state == ConnectionState.RECONNECTING ||
        busyAction == "connect"

    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isConnected, status.connectedSince) {
        if (!isConnected || status.connectedSince == null) {
            elapsed = 0L
            return@LaunchedEffect
        }
        while (true) {
            elapsed = (System.currentTimeMillis() / 1000 - status.connectedSince).coerceAtLeast(0L)
            delay(1000)
        }
    }

    val activeNode = status.activeNode
        ?: settings.selectedNodeId?.let { id -> nodes.firstOrNull { it.id == id } }
        ?: nodes.firstOrNull { it.alive && !it.excluded }
        ?: nodes.firstOrNull()

    val backups = if (status.backupNodes.isNotEmpty()) {
        status.backupNodes.take(3)
    } else {
        nodes.filter { it.id != activeNode?.id && it.alive && !it.excluded }.take(3)
    }

    val aliveCount = remember(nodes) { nodes.count { it.alive } }
    var paletteMenu by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Header Bar
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(p.cardBg)
                        .border(1.dp, p.border, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (isConnected) p.accent else p.textSecondary.copy(alpha = 0.5f))
                    )
                    Text("PulseVPN", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                    if (isConnected) {
                        Text(
                            text = "↓ ${formatSpeed(status.downBps)}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.accentText
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(p.cardBg)
                                .border(1.dp, p.border, CircleShape)
                                .clickable { paletteMenu = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Palette, contentDescription = "Цвет", tint = p.textSecondary, modifier = Modifier.size(18.dp))
                        }
                        DropdownMenu(
                            expanded = paletteMenu,
                            onDismissRequest = { paletteMenu = false },
                            containerColor = p.cardStrong
                        ) {
                            for (acc in AccentTheme.entries) {
                                DropdownMenuItem(
                                    text = {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Box(
                                                modifier = Modifier
                                                    .size(14.dp)
                                                    .clip(CircleShape)
                                                    .background(accentSwatchColor(acc, p.isDark))
                                                    .border(1.dp, p.border, CircleShape)
                                            )
                                            Text(
                                                acc.label,
                                                color = p.textPrimary,
                                                fontWeight = if (settings.accentColor == acc.id) FontWeight.Bold else FontWeight.Normal,
                                                fontSize = 13.sp
                                            )
                                        }
                                    },
                                    onClick = {
                                        onSelectAccent(acc)
                                        paletteMenu = false
                                    }
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(p.cardBg)
                            .border(1.dp, p.border, CircleShape)
                            .clickable { onToggleTheme() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (p.isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                            contentDescription = "Тема",
                            tint = p.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Hero Liquid Glass Card
        item {
            GlassHeroCard(highlighted = isConnected) {
                // Status row + timer
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusPulseDot(status.state)
                        Text(
                            text = when (status.state) {
                                ConnectionState.CONNECTED -> if (settings.autoSelectEnabled) "Автопилот · подключено к:" else "Подключено к:"
                                ConnectionState.SCANNING -> "Подбор лучшего узла..."
                                ConnectionState.CONNECTING -> "Подключение..."
                                ConnectionState.RECONNECTING -> "Переподключение..."
                                ConnectionState.ERROR -> "Ошибка подключения"
                                ConnectionState.DISCONNECTED -> "Готово к подключению:"
                            },
                            fontSize = 12.sp,
                            color = p.textSecondary
                        )
                    }
                    Text(
                        text = formatDuration(elapsed),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = p.textSecondary
                    )
                }

                Spacer(Modifier.height(14.dp))

                // Active Node + Latency + Star Pin
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CountryBadge(activeNode?.countryCode, size = 40.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = activeNode?.name ?: "Нет серверов",
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (activeNode != null) {
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(p.accentSoft)
                                            .border(1.dp, p.accentBorder, CircleShape)
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = activeNode.latencyMs?.let { "$it ms" } ?: activeNode.protocol.label,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.accentText
                                        )
                                    }
                                }
                            }
                            if (activeNode != null) {
                                Text(
                                    text = "${activeNode.protocol.label} · ${activeNode.subscriptionName}",
                                    fontSize = 11.sp,
                                    color = p.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (activeNode != null) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(if (activeNode.pinned) p.accentSoft else p.cardSubtle)
                                .border(1.dp, if (activeNode.pinned) p.accentBorder else p.border, CircleShape)
                                .clickable { onTogglePin(activeNode) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (activeNode.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                contentDescription = "Закрепить",
                                tint = if (activeNode.pinned) p.accentText else p.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                // Error banner if present
                if (status.lastError != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = status.lastError,
                        fontSize = 11.sp,
                        color = p.danger,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.danger.copy(alpha = 0.12f))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                // Minimalist Live Speed Sparkline & Session Traffic Strip (when connected)
                if (isConnected) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        SpeedSparkline(
                            samples = speedHistory,
                            lineColor = p.accent,
                            modifier = Modifier
                                .weight(1f)
                                .height(30.dp)
                        )
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "↓ ${formatSpeed(status.downBps)} · ↑ ${formatSpeed(status.upBps)}",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = p.accentText,
                                maxLines = 1,
                                softWrap = false
                            )
                            Text(
                                text = "Сессия: ↓${formatBytes(status.totalDown)} · ↑${formatBytes(status.totalUp)}",
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                color = p.textSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Live Service Reachability Badges (YouTube / Telegram / TikTok / ...)
                if (isConnected && settings.autoSelect.serviceCheckEnabled && serviceReport != null && serviceReport.results.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Сервисы:", fontSize = 11.sp, color = p.textSecondary)
                        for (item in serviceReport.results) {
                            val badgeColor = if (item.ok) p.accentText else p.danger
                            val badgeBg = if (item.ok) p.accentSoft else p.danger.copy(alpha = 0.14f)
                            val badgeBorder = if (item.ok) p.accentBorder else p.danger.copy(alpha = 0.45f)
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(badgeBg)
                                    .border(1.dp, badgeBorder, CircleShape)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = if (item.ok) "✓ ${item.label}" else "✕ ${item.label}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = badgeColor,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (item.ok && item.latencyMs != null) {
                                    Text(
                                        text = "${item.latencyMs}",
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = p.textSecondary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }

                // Quick Backup Server Chips
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Запасные:", fontSize = 11.sp, color = p.textSecondary)
                    if (backups.isEmpty()) {
                        Text(
                            if (nodes.isEmpty()) "Добавьте подписки во вкладке «Серверы»" else "Заполнятся автоматически",
                            fontSize = 11.sp,
                            color = p.textSecondary.copy(alpha = 0.7f)
                        )
                    } else {
                        for (b in backups) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(p.cardSubtle)
                                    .border(1.dp, p.border, CircleShape)
                                    .clickable { onSelectNode(b.id) }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                CountryBadge(b.countryCode, size = 18.dp)
                                Text(
                                    b.name,
                                    fontSize = 11.sp,
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.width(84.dp)
                                )
                                b.latencyMs?.let { ms ->
                                    Text(
                                        "$ms",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = latencyColor(ms, p)
                                    )
                                }
                            }
                        }
                    }
                }

                // Live scan progress bar inside hero when scanning
                if (scanProgress.running && scanProgress.total > 0) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { (scanProgress.tested.toFloat() / scanProgress.total).coerceIn(0.05f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                        color = p.accent,
                        trackColor = p.cardSubtle
                    )
                }

                // Connect / Disconnect + Next Best Node
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(CircleShape)
                            .background(if (isConnected) p.accentSoft else p.accent)
                            .border(1.dp, if (isConnected) p.accentBorder else Color.Transparent, CircleShape)
                            .clickable(enabled = !isBusyConnect) {
                                if (isConnected) onDisconnect() else onConnect()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isBusyConnect) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = if (isConnected) p.accentText else p.accentFg
                                )
                            }
                            Text(
                                text = when {
                                    status.state == ConnectionState.SCANNING && scanProgress.running ->
                                        "Подбор (${scanProgress.tested}/${scanProgress.total} · ${scanProgress.aliveFound})"
                                    isBusyConnect -> "Подключение..."
                                    isConnected -> "Отключиться"
                                    else -> "Подключиться"
                                },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isConnected) p.accentText else p.accentFg
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = isConnected && busyAction != "next") { onSwitchNext() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SkipNext,
                            contentDescription = "Следующий лучший узел",
                            tint = if (isConnected) p.textPrimary else p.textSecondary.copy(alpha = 0.4f),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                // 3 Compact Quick Toggles
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuickToggleTile(
                        icon = Icons.Rounded.Bolt,
                        title = "Умный автовыбор",
                        subtitle = "Автоподбор, защита от прыжков и failover",
                        checked = settings.autoSelectEnabled,
                        onCheckedChange = onToggleAutoSelect
                    )
                    QuickToggleTile(
                        icon = Icons.Rounded.Tune,
                        title = "Раздельная маршрутизация",
                        subtitle = "РФ, банки и локальное напрямую, остальное в VPN",
                        checked = settings.splitRoutingEnabled,
                        onCheckedChange = onToggleSplit
                    )
                    QuickToggleTile(
                        icon = Icons.Rounded.Shield,
                        title = "AdBlock через DNS",
                        subtitle = "Блокировка рекламы и трекеров во всех приложениях",
                        checked = settings.adblockEnabled,
                        onCheckedChange = onToggleAdblock
                    )
                }
            }
        }

        // 2 Compact Operational Tiles (Subscriptions + Pool)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GlassCard(modifier = Modifier.weight(1f), padding = 14.dp) {
                    Text("Подписки", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "${subscriptions.count { it.enabled }} акт. · $aliveCount/${nodes.size}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = p.textSecondary
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "subs") { onRefreshSubs() }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (busyAction == "subs") "Обновление..." else "Обновить",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.textPrimary
                        )
                    }
                }

                GlassCard(modifier = Modifier.weight(1f), padding = 14.dp) {
                    Text("Пул автовыбора", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        if (scanProgress.running) "${scanProgress.tested}/${scanProgress.total} · ${scanProgress.aliveFound} жив."
                        else "Топ-${status.poolCount.takeIf { it > 0 } ?: settings.autoSelect.poolSize} · ${status.avgPoolLatencyMs?.let { "$it ms" } ?: "—"}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = p.textSecondary
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = !scanProgress.running && busyAction != "scan") { onScanOrTestPool() }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (scanProgress.running || busyAction == "scan") "Скан..." else if (isConnected) "Проверить пул" else "Сканировать",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.textPrimary
                        )
                    }
                }
            }
        }

        // Dedicated Multi-Site IP, Country, Ping & DNS Leak Card
        item {
            GlassCard(padding = 16.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(p.accentSoft)
                                .border(1.dp, p.accentBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Public, contentDescription = null, tint = p.accentText, modifier = Modifier.size(18.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "IP, локация и пинг",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "5 сервисов + проверка DNS",
                                fontSize = 11.sp,
                                color = p.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "ip") { onCheckIp() }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                            Text(
                                if (busyAction == "ip") "..." else "Проверить",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = p.textPrimary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                if (multiIp == null) {
                    Text(
                        "Запустится автоматически после подключения или нажмите «Проверить».",
                        fontSize = 11.sp,
                        color = p.textSecondary
                    )
                } else {
                    // Primary IP strip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(14.dp))
                            .clickable(enabled = multiIp.primaryIp != null) {
                                multiIp.primaryIp?.let {
                                    clipboard.setText(AnnotatedString(it))
                                    onCopyToast("IP скопирован: $it")
                                }
                            }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CountryBadge(multiIp.primaryCountryCode, size = 32.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = buildString {
                                        append(multiIp.primaryCountry ?: "Не определено")
                                        if (!multiIp.primaryCity.isNullOrBlank()) append(", ${multiIp.primaryCity}")
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        multiIp.primaryIp ?: "—",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = p.textSecondary
                                    )
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(11.dp))
                                }
                            }
                        }

                        multiIp.avgLatencyMs?.let { avg ->
                            Text(
                                "$avg ms",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = latencyColor(avg, p)
                            )
                        }
                    }

                    // Per-site horizontal chips
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (s in multiIp.sites) {
                            Column(
                                modifier = Modifier
                                    .width(116.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(p.cardSubtle)
                                    .border(1.dp, p.border, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(s.site, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary, maxLines = 1)
                                    Text(
                                        if (s.ok && s.latencyMs != null) "${s.latencyMs}ms" else "Err",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (s.ok) latencyColor(s.latencyMs, p) else p.danger
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = if (s.kind == "geoip") {
                                        if (s.ok) "${s.countryCode ?: "??"} · ${s.ip ?: "—"}" else "Нет ответа"
                                    } else {
                                        if (s.ok) "204 OK" else "Нет ответа"
                                    },
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = p.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // DNS Leak Row
                    multiIp.dnsLeak?.let { dns ->
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(p.cardSubtle)
                                .border(1.dp, p.border, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Системный DNS", fontSize = 10.sp, color = p.textSecondary)
                                Text(
                                    if (dns.ok) "${dns.resolverIp} · ${dns.resolverGeo ?: ""}" else dns.error ?: "Не определён",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (dns.ok) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (dns.leakSuspected) p.warn.copy(alpha = 0.16f) else p.accentSoft)
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        if (dns.leakSuspected) "Утечка!" else "Чисто",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (dns.leakSuspected) p.warn else p.accentText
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

@Composable
private fun StatusPulseDot(state: ConnectionState) {
    val p = LocalPulsePalette.current
    val inf = rememberInfiniteTransition(label = "pulse")
    val scale by inf.animateFloat(
        initialValue = 1f,
        targetValue = 2.1f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Restart),
        label = "scale"
    )
    val dotColor = when (state) {
        ConnectionState.CONNECTED -> p.accent
        ConnectionState.CONNECTING, ConnectionState.SCANNING, ConnectionState.RECONNECTING -> p.warn
        ConnectionState.ERROR -> p.danger
        ConnectionState.DISCONNECTED -> p.textSecondary.copy(alpha = 0.45f)
    }
    Box(modifier = Modifier.size(12.dp), contentAlignment = Alignment.Center) {
        if (state == ConnectionState.CONNECTED) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .scale(scale)
                    .clip(CircleShape)
                    .background(dotColor.copy(alpha = (1f - (scale - 1f) / 1.1f).coerceIn(0f, 0.5f)))
            )
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
    }
}

@Composable
private fun QuickToggleTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val p = LocalPulsePalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(p.cardSubtle)
            .border(1.dp, if (checked) p.accentBorder.copy(alpha = 0.5f) else p.border, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(if (checked) p.accentSoft else p.cardBg)
                    .border(1.dp, if (checked) p.accentBorder else p.border, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = if (checked) p.accentText else p.textSecondary, modifier = Modifier.size(16.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, fontSize = 10.sp, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(8.dp))
        GlassToggle(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SpeedSparkline(
    samples: List<Long>,
    lineColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val pts = if (samples.size >= 2) samples else listOf(0L, 0L)
        val maxVal = (pts.maxOrNull() ?: 0L).coerceAtLeast(16_384L).toFloat()
        val w = size.width
        val h = size.height
        val stepX = w / (pts.size - 1).coerceAtLeast(1)

        val linePath = Path()
        val fillPath = Path()

        pts.forEachIndexed { i, v ->
            val x = i * stepX
            val ratio = (v.toFloat() / maxVal).coerceIn(0f, 1f)
            val y = h - (ratio * (h - 4f)) - 2f
            if (i == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(lineColor.copy(alpha = 0.25f), Color.Transparent)
            )
        )
        drawPath(
            path = linePath,
            color = lineColor,
            style = Stroke(width = 2.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}
