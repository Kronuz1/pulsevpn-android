package dev.pulsevpn.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pulsevpn.android.model.LiveConnection
import dev.pulsevpn.android.model.LogEntry
import dev.pulsevpn.android.ui.components.GlassCard
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.formatBytes
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogsScreen(
    isConnected: Boolean,
    connections: List<LiveConnection>,
    logs: List<LogEntry>,
    onRefreshConnections: () -> Unit,
    onCloseAllConnections: () -> Unit,
    onClearLogs: () -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalPulsePalette.current
    val clipboard = LocalClipboardManager.current
    var subTab by remember { mutableIntStateOf(0) } // 0 = Соединения, 1 = Логи
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(subTab, isConnected) {
        if (subTab == 0 && isConnected) {
            while (true) {
                onRefreshConnections()
                delay(1500)
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Монитор",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 10.dp)
                )

                if (subTab == 0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(p.cardBg)
                                .border(1.dp, p.border, CircleShape)
                                .clickable(enabled = isConnected) { onRefreshConnections() }
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Обновить", tint = p.textPrimary, modifier = Modifier.size(16.dp))
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(p.cardBg)
                                .border(1.dp, p.border, CircleShape)
                                .clickable(enabled = isConnected && connections.isNotEmpty()) { onCloseAllConnections() }
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Rounded.Close, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                                Text("Сбросить все", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(p.cardBg)
                                .border(1.dp, p.border, CircleShape)
                                .clickable(enabled = logs.isNotEmpty()) {
                                    val dumped = logs.reversed().joinToString("\n") { e ->
                                        "[${timeFmt.format(Date(e.timestamp * 1000L))}] [${e.level.uppercase()}] [${e.source}] ${e.message}"
                                    }
                                    clipboard.setText(AnnotatedString(dumped))
                                    onToast("Логи скопированы (${logs.size} строк)")
                                }
                                .padding(horizontal = 11.dp, vertical = 7.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(13.dp))
                                Text("Копировать", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, softWrap = false)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(p.cardBg)
                                .border(1.dp, p.border, CircleShape)
                                .clickable(enabled = logs.isNotEmpty()) { onClearLogs() }
                                .padding(horizontal = 11.dp, vertical = 7.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                                Text("Очистить", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }

        // Segmented switcher
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(p.cardBg)
                    .border(1.dp, p.border, CircleShape)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val tabs = listOf("Соединения (${connections.size})", "Логи (${logs.size})")
                tabs.forEachIndexed { idx, label ->
                    val active = subTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(if (active) p.accent else Color.Transparent)
                            .clickable { subTab = idx }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (active) p.accentFg else p.textSecondary
                        )
                    }
                }
            }
        }

        if (subTab == 0) {
            if (!isConnected) {
                item {
                    GlassCard {
                        Text(
                            "VPN отключён. Подключитесь на главном экране, чтобы видеть активные соединения в реальном времени.",
                            fontSize = 12.sp,
                            color = p.textSecondary
                        )
                    }
                }
            } else if (connections.isEmpty()) {
                item {
                    GlassCard {
                        Text(
                            "Нет активных соединений.",
                            fontSize = 12.sp,
                            color = p.textSecondary
                        )
                    }
                }
            } else {
                items(connections, key = { it.id }) { conn ->
                    GlassCard(cornerRadius = 16.dp, padding = 12.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${conn.host}:${conn.destinationPort}",
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "${conn.network.uppercase()} · ${conn.rule.ifBlank { "default" }}",
                                    fontSize = 10.sp,
                                    color = p.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Column(horizontalAlignment = Alignment.End) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (conn.isDirect) p.cardSubtle else p.accentSoft)
                                        .border(1.dp, if (conn.isDirect) p.border else p.accentBorder, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (conn.isDirect) "DIRECT" else "PROXY",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = if (conn.isDirect) p.textSecondary else p.accentText
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = "↓${formatBytes(conn.download)} ↑${formatBytes(conn.upload)}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = p.textSecondary
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (logs.isEmpty()) {
                item {
                    GlassCard {
                        Text("Журнал пока пуст.", fontSize = 12.sp, color = p.textSecondary)
                    }
                }
            } else {
                items(logs.take(250)) { entry ->
                    val lvlColor = when (entry.level.lowercase()) {
                        "error" -> p.danger
                        "warn" -> p.warn
                        else -> p.accentText
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.cardBg)
                            .border(1.dp, p.border, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = timeFmt.format(Date(entry.timestamp * 1000L)),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary
                        )
                        Text(
                            text = entry.source,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = lvlColor
                        )
                        Text(
                            text = entry.message,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}
