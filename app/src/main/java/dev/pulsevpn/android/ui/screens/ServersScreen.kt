package dev.pulsevpn.android.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.pulsevpn.android.data.Parsers
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.ScanProgress
import dev.pulsevpn.android.model.Subscription
import dev.pulsevpn.android.ui.components.CountryBadge
import dev.pulsevpn.android.ui.components.GlassCard
import dev.pulsevpn.android.ui.components.GlassToggle
import dev.pulsevpn.android.ui.components.ProtocolChip
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.formatBytes
import dev.pulsevpn.android.ui.theme.latencyColor

@Composable
fun ServersScreen(
    subscriptions: List<Subscription>,
    nodes: List<ProxyNode>,
    activeNodeId: String?,
    scanProgress: ScanProgress,
    busyAction: String?,
    onAddSubscription: (String, String) -> Unit,
    onAddBulk: (List<String>) -> Unit,
    onImportFromText: (String) -> Unit,
    onScanQr: () -> Unit,
    onToggleSubscription: (String, Boolean) -> Unit,
    onRenameSubscription: (String, String) -> Unit,
    onScanSubscription: (String) -> Unit,
    onDeleteSubscription: (String) -> Unit,
    onRefreshSubscriptions: (Set<String>?) -> Unit,
    onScanAll: () -> Unit,
    onCancelScan: () -> Unit,
    onDeleteDeadNodes: () -> Unit,
    onSelectNode: (String) -> Unit,
    onTogglePin: (ProxyNode) -> Unit,
    onToggleExclude: (ProxyNode) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalPulsePalette.current
    val clipboard = LocalClipboardManager.current
    var subName by remember { mutableStateOf("") }
    var subUrl by remember { mutableStateOf("") }
    var bulkOpen by remember { mutableStateOf(false) }
    var bulkText by remember { mutableStateOf("") }

    var searchQuery by remember { mutableStateOf("") }
    var protoFilter by remember { mutableStateOf<Protocol?>(null) }
    var onlyAlive by remember { mutableStateOf(false) }

    var renamingSub by remember { mutableStateOf<Subscription?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var sharingNode by remember { mutableStateOf<ProxyNode?>(null) }

    val deadCount = remember(nodes) { nodes.count { !it.alive && it.lastTested != null && !it.pinned } }

    val filtered = remember(nodes, searchQuery, protoFilter, onlyAlive) {
        val q = searchQuery.trim().lowercase()
        nodes.filter { n ->
            if (protoFilter != null && n.protocol != protoFilter) return@filter false
            if (onlyAlive && !n.alive) return@filter false
            if (q.isNotEmpty()) {
                return@filter n.name.lowercase().contains(q) ||
                    n.server.lowercase().contains(q) ||
                    n.subscriptionName.lowercase().contains(q) ||
                    (n.countryCode?.lowercase()?.contains(q) == true)
            }
            true
        }
    }

    val tfColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = p.accentBorder,
        unfocusedBorderColor = p.border,
        focusedTextColor = p.textPrimary,
        unfocusedTextColor = p.textPrimary,
        focusedContainerColor = p.cardSubtle,
        unfocusedContainerColor = p.cardSubtle,
        cursorColor = p.accent
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp)
                ) {
                    Text(
                        "Серверы и подписки",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${subscriptions.size} подп. · ${nodes.count { it.alive }} живых / ${nodes.size}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = p.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(p.cardBg)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "subs") { onRefreshSubscriptions(null) },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Обновить все", tint = p.textPrimary, modifier = Modifier.size(18.dp))
                    }
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(CircleShape)
                            .background(if (scanProgress.running) p.danger.copy(alpha = 0.18f) else p.accent)
                            .border(1.dp, if (scanProgress.running) p.danger.copy(alpha = 0.55f) else Color.Transparent, CircleShape)
                            .clickable {
                                if (scanProgress.running) onCancelScan() else onScanAll()
                            }
                            .padding(horizontal = 13.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(
                                if (scanProgress.running) Icons.Rounded.Stop else Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = if (scanProgress.running) p.danger else p.accentFg,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                if (scanProgress.running) "Стоп ${scanProgress.tested}/${scanProgress.total}" else "Скан",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (scanProgress.running) p.danger else p.accentFg,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // Add Subscription Card
        item {
            GlassCard(padding = 14.dp) {
                OutlinedTextField(
                    value = subUrl,
                    onValueChange = { subUrl = it },
                    placeholder = { Text("URL подписки или vless:// / hy2://", fontSize = 12.sp, color = p.textSecondary) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = subName,
                        onValueChange = { subName = it },
                        placeholder = {
                            Text(
                                "Имя (пусто = авто)",
                                fontSize = 12.sp,
                                color = p.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = tfColors,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .height(50.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(p.accent)
                            .clickable(enabled = subUrl.isNotBlank() && busyAction != "subs") {
                                onAddSubscription(subName, subUrl)
                                subName = ""
                                subUrl = ""
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Добавить", tint = p.accentFg)
                    }
                    Box(
                        modifier = Modifier
                            .height(50.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (bulkOpen) p.accentSoft else p.cardSubtle)
                            .border(1.dp, if (bulkOpen) p.accentBorder else p.border, RoundedCornerShape(14.dp))
                            .clickable { bulkOpen = !bulkOpen }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.PlaylistAdd, contentDescription = "Списком", tint = if (bulkOpen) p.accentText else p.textPrimary)
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "subs") {
                                val text = clipboard.getText()?.text.orEmpty()
                                onImportFromText(text)
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                            Text("Из буфера", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, softWrap = false)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "subs") { onScanQr() }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                            Text("QR-код", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.textPrimary, maxLines = 1, softWrap = false)
                        }
                    }
                }

                if (bulkOpen) {
                    Spacer(Modifier.height(10.dp))
                    Text("Вставьте 15–20 ссылок (по одной на строку) — дубли пропустятся, названия определятся сами:", fontSize = 11.sp, color = p.textSecondary)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = bulkText,
                        onValueChange = { bulkText = it },
                        minLines = 4,
                        maxLines = 6,
                        placeholder = { Text("https://sub1...\nhttps://sub2...", fontSize = 11.sp, color = p.textSecondary) },
                        shape = RoundedCornerShape(14.dp),
                        colors = tfColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.accent)
                            .clickable(enabled = bulkText.isNotBlank() && busyAction != "subs") {
                                val urls = bulkText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                onAddBulk(urls)
                                bulkText = ""
                                bulkOpen = false
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Добавить списком", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.accentFg)
                    }
                }
            }
        }

        // Subscriptions List
        items(subscriptions, key = { "sub_${it.id}" }) { sub ->
            GlassCard(padding = 14.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(sub.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${sub.aliveCount} живых / ${sub.nodeCount} узлов",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary
                        )
                    }
                    GlassToggle(checked = sub.enabled, onCheckedChange = { onToggleSubscription(sub.id, it) })
                }

                val used = if (sub.uploadBytes != null && sub.downloadBytes != null) sub.uploadBytes + sub.downloadBytes else null
                if (used != null && sub.totalBytes != null && sub.totalBytes > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text("Трафик: ${formatBytes(used)} / ${formatBytes(sub.totalBytes)}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = p.textSecondary)
                } else if (sub.totalBytes == 0L) {
                    Spacer(Modifier.height(4.dp))
                    Text("Трафик: безлимит", fontSize = 11.sp, color = p.textSecondary)
                }

                if (sub.lastError != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(sub.lastError, fontSize = 11.sp, color = p.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            modifier = Modifier.clickable(enabled = busyAction != "subs") { onRefreshSubscriptions(setOf(sub.id)) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = p.accentText, modifier = Modifier.size(14.dp))
                            Text("Обновить", fontSize = 11.sp, color = p.accentText, maxLines = 1, softWrap = false)
                        }
                        Row(
                            modifier = Modifier.clickable(enabled = !scanProgress.running) { onScanSubscription(sub.id) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.Rounded.Bolt, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                            Text("Скан", fontSize = 11.sp, color = p.textPrimary, maxLines = 1, softWrap = false)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = "Копировать URL",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable {
                                    clipboard.setText(AnnotatedString(sub.url))
                                    onToast("URL скопирован")
                                }
                        )
                        Icon(
                            Icons.Rounded.Edit,
                            contentDescription = "Переименовать",
                            tint = p.textSecondary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable {
                                    renamingSub = sub
                                    renameInput = sub.name
                                }
                        )
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = "Удалить",
                            tint = p.danger.copy(alpha = 0.85f),
                            modifier = Modifier
                                .size(17.dp)
                                .clickable { onDeleteSubscription(sub.id) }
                        )
                    }
                }
            }
        }

        // Node Search & Filters
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp)) },
                    placeholder = { Text("Поиск среди ${nodes.size} узлов...", fontSize = 12.sp, color = p.textSecondary) },
                    singleLine = true,
                    shape = CircleShape,
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterPill("Все", protoFilter == null) { protoFilter = null }
                    for (pr in Protocol.entries) {
                        FilterPill(pr.label, protoFilter == pr) { protoFilter = if (protoFilter == pr) null else pr }
                    }
                    FilterPill("Только живые", onlyAlive) { onlyAlive = !onlyAlive }
                    if (deadCount > 0) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(p.danger.copy(alpha = 0.12f))
                                .border(1.dp, p.danger.copy(alpha = 0.4f), CircleShape)
                                .clickable { onDeleteDeadNodes() }
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = p.danger, modifier = Modifier.size(13.dp))
                            Text("Убрать мёртвые ($deadCount)", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = p.danger, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Nodes List (capped cleanly at 200 visible rows for 120Hz scroll)
        items(filtered.take(200), key = { "node_${it.id}" }) { node ->
            val isActive = node.id == activeNodeId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isActive) p.accentSoft else p.cardBg)
                    .border(1.dp, if (isActive) p.accentBorder else p.border, RoundedCornerShape(16.dp))
                    .clickable { onSelectNode(node.id) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CountryBadge(node.countryCode, size = 30.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                node.name,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (node.excluded) p.textSecondary else p.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            ProtocolChip(node.protocol)
                        }
                        Text(
                            "${node.subscriptionName} · ${node.server}:${node.port}",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (node.alive && node.latencyMs != null) "${node.latencyMs}ms" else if (node.lastTested != null) "Off" else "—",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = if (node.alive) latencyColor(node.latencyMs, p) else p.textSecondary
                    )
                    Icon(
                        imageVector = Icons.Rounded.QrCode2,
                        contentDescription = "Поделиться QR",
                        tint = p.textSecondary,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { sharingNode = node }
                    )
                    Icon(
                        imageVector = if (node.pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = "Закрепить",
                        tint = if (node.pinned) p.accentText else p.textSecondary,
                        modifier = Modifier
                            .size(19.dp)
                            .clickable { onTogglePin(node) }
                    )
                    Icon(
                        imageVector = Icons.Rounded.Block,
                        contentDescription = "Исключить",
                        tint = if (node.excluded) p.danger else p.textSecondary.copy(alpha = 0.7f),
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { onToggleExclude(node) }
                    )
                }
            }
        }
    }

    // Rename Subscription Dialog
    renamingSub?.let { sub ->
        AlertDialog(
            onDismissRequest = { renamingSub = null },
            containerColor = p.cardStrong,
            title = { Text("Переименовать подписку", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameSubscription(sub.id, renameInput)
                    renamingSub = null
                }) {
                    Text("Сохранить", color = p.accentText, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingSub = null }) {
                    Text("Отмена", color = p.textSecondary)
                }
            }
        )
    }

    // Share Node QR & URI Dialog
    sharingNode?.let { node ->
        val shareUri = remember(node.id) { Parsers.buildShareUri(node) }
        val qrBmp = remember(shareUri) { generateQrBitmap(shareUri, 512) }
        AlertDialog(
            onDismissRequest = { sharingNode = null },
            containerColor = p.cardStrong,
            title = {
                Column {
                    Text(node.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${node.protocol.label} · ${node.server}:${node.port}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = p.textSecondary)
                }
            },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (qrBmp != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White)
                                .padding(12.dp)
                        ) {
                            Image(
                                bitmap = qrBmp,
                                contentDescription = "QR-код узла",
                                modifier = Modifier.size(210.dp)
                            )
                        }
                    }
                    Text(
                        text = shareUri,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = p.textSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(shareUri))
                    onToast("Ссылка узла скопирована")
                    sharingNode = null
                }) {
                    Text("Копировать ссылку", color = p.accentText, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { sharingNode = null }) {
                    Text("Закрыть", color = p.textSecondary)
                }
            }
        )
    }
}

private fun generateQrBitmap(text: String, sizePx: Int): ImageBitmap? = runCatching {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    for (x in 0 until sizePx) {
        for (y in 0 until sizePx) {
            bmp.setPixel(x, y, if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    bmp.asImageBitmap()
}.getOrNull()

@Composable
private fun FilterPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val p = LocalPulsePalette.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) p.accent else p.cardBg)
            .border(1.dp, if (selected) Color.Transparent else p.border, CircleShape)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (selected) p.accentFg else p.textSecondary
        )
    }
}
