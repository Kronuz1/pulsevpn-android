package dev.pulsevpn.android.ui.screens

import android.util.LruCache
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
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.pulsevpn.android.data.RoutingPresets
import dev.pulsevpn.android.engine.RuleSetManager
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.AppTunnelMode
import dev.pulsevpn.android.model.InstalledAppInfo
import dev.pulsevpn.android.model.RoutingMode
import dev.pulsevpn.android.ui.components.GlassCard
import dev.pulsevpn.android.ui.components.GlassToggle
import dev.pulsevpn.android.ui.theme.LocalPulsePalette

@Composable
fun RoutingScreen(
    settings: AppSettings,
    installedApps: List<InstalledAppInfo>,
    rulesetStatus: Map<String, Boolean>,
    busyAction: String?,
    onSaveSettings: ((AppSettings) -> AppSettings) -> Unit,
    onUpdateRulesets: () -> Unit,
    onAutoDetectRuApps: () -> Unit,
    onToggleAppPackage: (InstalledAppInfo, Boolean) -> Unit
) {
    val p = LocalPulsePalette.current
    var sectionTab by remember { mutableStateOf("presets") } // "presets" | "apps" | "domains"
    var presetCat by remember { mutableStateOf("services") }
    var appQuery by remember { mutableStateOf("") }
    var appFilter by remember { mutableStateOf("all") } // "all" | "selected" | "ru" | "system"

    var directDomainsText by remember(settings.routing.directDomains) {
        mutableStateOf(settings.routing.directDomains.joinToString("\n"))
    }
    var proxyDomainsText by remember(settings.routing.proxyDomains) {
        mutableStateOf(settings.routing.proxyDomains.joinToString("\n"))
    }

    val isBypassMode = settings.routing.appTunnelMode == AppTunnelMode.BYPASS_SELECTED
    val activePkgSet = remember(settings.routing.excludedPackages, settings.routing.allowedPackages, isBypassMode) {
        if (isBypassMode) settings.routing.excludedPackages.toSet() else settings.routing.allowedPackages.toSet()
    }
    val detectedRuCount = remember(installedApps) { installedApps.count { it.ruCategory != null } }

    val filteredApps = remember(installedApps, appQuery, appFilter, activePkgSet) {
        val q = appQuery.trim().lowercase()
        installedApps.filter { app ->
            when (appFilter) {
                "selected" -> if (app.packageName !in activePkgSet) return@filter false
                "ru" -> if (app.ruCategory == null) return@filter false
                "system" -> if (!app.isSystem) return@filter false
                else -> if (app.isSystem && app.packageName !in activePkgSet) return@filter false
            }
            if (q.isNotEmpty()) {
                return@filter app.label.lowercase().contains(q) ||
                    app.packageName.lowercase().contains(q) ||
                    (app.ruCategory?.lowercase()?.contains(q) == true)
            }
            true
        }.sortedWith(
            compareByDescending<InstalledAppInfo> { it.packageName in activePkgSet }
                .thenByDescending { it.ruCategory != null }
                .thenBy { it.label.lowercase() }
        )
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
            Column {
                Text("Маршрутизация", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Text("Пресеты, Split Tunneling по приложениям Android и базы .srs", fontSize = 11.sp, color = p.textSecondary)
            }
        }

        // Mode selector
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val modes = listOf(
                    RoutingMode.RULE to "По правилам",
                    RoutingMode.GLOBAL to "Весь трафик",
                    RoutingMode.DIRECT to "Напрямую"
                )
                for ((m, label) in modes) {
                    val active = settings.routingMode == m
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (active) p.accent else p.cardBg)
                            .border(1.dp, if (active) Color.Transparent else p.border, RoundedCornerShape(16.dp))
                            .clickable {
                                onSaveSettings {
                                    it.copy(routingMode = m, splitRoutingEnabled = m == RoutingMode.RULE)
                                }
                            }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (active) p.accentFg else p.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        // Sub-section switcher
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(p.cardBg)
                    .border(1.dp, p.border, CircleShape)
                    .padding(4.dp)
            ) {
                val tabs = listOf(
                    "presets" to "Пресеты",
                    "apps" to "Прилож. (${activePkgSet.size})",
                    "domains" to "Домены / .srs"
                )
                for ((id, label) in tabs) {
                    val active = sectionTab == id
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(if (active) p.accent else Color.Transparent)
                            .clickable { sectionTab = id }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (active) p.accentFg else p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (sectionTab == "presets") {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((cat, label) in listOf("services" to "Сервисы и ИИ", "games" to "Мобильные игры")) {
                        val active = presetCat == cat
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) p.accentSoft else p.cardBg)
                                .border(1.dp, if (active) p.accentBorder else p.border, CircleShape)
                                .clickable { presetCat = cat }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (active) p.accentText else p.textSecondary)
                        }
                    }
                }
            }

            items(RoutingPresets.all.filter { it.category == presetCat }, key = { it.id }) { preset ->
                val cur = settings.routing.presets[preset.id] ?: "default"
                GlassCard(
                    padding = 14.dp,
                    borderColor = when (cur) {
                        "proxy" -> p.accentBorder
                        "direct" -> Color(0xFF38BDF8).copy(alpha = 0.4f)
                        else -> null
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(preset.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                            Text(preset.description, fontSize = 11.sp, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .padding(3.dp)
                    ) {
                        for ((modeId, label) in listOf("default" to "Авто", "direct" to "Прямо", "proxy" to "VPN")) {
                            val sel = cur == modeId
                            val bg = when {
                                sel && modeId == "proxy" -> p.accent
                                sel && modeId == "direct" -> Color(0xFF0EA5E9)
                                sel -> p.cardStrong
                                else -> Color.Transparent
                            }
                            val fg = when {
                                sel && modeId == "proxy" -> p.accentFg
                                sel && modeId == "direct" -> Color.White
                                sel -> p.textPrimary
                                else -> p.textSecondary
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(CircleShape)
                                    .background(bg)
                                    .clickable {
                                        onSaveSettings { s ->
                                            val next = s.routing.presets.toMutableMap()
                                            next[preset.id] = modeId
                                            s.copy(routing = s.routing.copy(presets = next))
                                        }
                                    }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = fg)
                            }
                        }
                    }
                }
            }
        } else if (sectionTab == "apps") {
            item {
                GlassCard(padding = 14.dp) {
                    // Master toggle for Per-App Split Tunneling
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                "Туннелирование приложений",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                if (!settings.routing.appSplitEnabled) "Все приложения идут по общим правилам"
                                else if (isBypassMode) "Отмеченные идут напрямую без VPN (${activePkgSet.size})"
                                else "Только отмеченные идут через VPN (${activePkgSet.size})",
                                fontSize = 11.sp,
                                color = p.textSecondary
                            )
                        }
                        GlassToggle(
                            checked = settings.routing.appSplitEnabled,
                            onCheckedChange = { v ->
                                onSaveSettings { it.copy(routing = it.routing.copy(appSplitEnabled = v)) }
                            }
                        )
                    }

                    if (settings.routing.appSplitEnabled) {
                        Spacer(Modifier.height(10.dp))
                        // Mode segmented switch: Bypass (Whitelist) vs Only Selected (VPN list)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                                .background(p.cardSubtle)
                                .border(1.dp, p.border, CircleShape)
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            val appModes = listOf(
                                AppTunnelMode.BYPASS_SELECTED to "Без VPN (белый)",
                                AppTunnelMode.ONLY_SELECTED to "Только в VPN"
                            )
                            for ((mode, label) in appModes) {
                                val sel = settings.routing.appTunnelMode == mode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(CircleShape)
                                        .background(if (sel) p.accent else Color.Transparent)
                                        .clickable {
                                            onSaveSettings { it.copy(routing = it.routing.copy(appTunnelMode = mode)) }
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (sel) p.accentFg else p.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // Smart Russian / Bank auto-detector strip (shown in Bypass mode)
                        if (isBypassMode) {
                            Spacer(Modifier.height(10.dp))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(p.cardSubtle)
                                    .border(1.dp, p.border, RoundedCornerShape(14.dp))
                                    .padding(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                        Text(
                                            "Автоопределение банков и РФ",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "Найдено на телефоне: $detectedRuCount (банки, Госуслуги, маркеты, Яндекс)",
                                            fontSize = 10.sp,
                                            color = p.textSecondary
                                        )
                                    }
                                    GlassToggle(
                                        checked = settings.routing.autoDetectRuApps,
                                        onCheckedChange = { v ->
                                            onSaveSettings { it.copy(routing = it.routing.copy(autoDetectRuApps = v)) }
                                        }
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(CircleShape)
                                        .background(p.accentSoft)
                                        .border(1.dp, p.accentBorder, CircleShape)
                                        .clickable { onAutoDetectRuApps() }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = p.accentText, modifier = Modifier.size(14.dp))
                                        Text(
                                            "Найти и добавить все РФ-приложения ($detectedRuCount)",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.accentText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = appQuery,
                        onValueChange = { appQuery = it },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = p.textSecondary, modifier = Modifier.size(18.dp)) },
                        placeholder = { Text("Поиск приложения или пакета...", fontSize = 12.sp, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        shape = CircleShape,
                        colors = tfColors,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val filters = listOf(
                            "all" to "Все",
                            "selected" to "Выбранные (${activePkgSet.size})",
                            "ru" to "РФ и банки ($detectedRuCount)",
                            "system" to "Системные"
                        )
                        for ((id, label) in filters) {
                            val active = appFilter == id
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (active) p.accent else p.cardSubtle)
                                    .border(1.dp, if (active) Color.Transparent else p.border, CircleShape)
                                    .clickable { appFilter = id }
                                    .padding(horizontal = 11.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    label,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) p.accentFg else p.textSecondary,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            items(filteredApps.take(200), key = { it.packageName }) { app ->
                val checked = app.packageName in activePkgSet
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (checked) p.accentSoft else p.cardBg)
                        .border(1.dp, if (checked) p.accentBorder else p.border, RoundedCornerShape(14.dp))
                        .clickable { onToggleAppPackage(app, !checked) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    AppIconBadge(packageName = app.packageName)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                app.label,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = p.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (app.ruCategory != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(p.cardSubtle)
                                        .border(1.dp, p.border, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 6.dp, vertical = 1.dp)
                                ) {
                                    Text(
                                        app.ruCategory,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = p.accentText,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        Text(
                            app.packageName,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { want -> onToggleAppPackage(app, want) },
                        colors = CheckboxDefaults.colors(checkedColor = p.accent, checkmarkColor = p.accentFg, uncheckedColor = p.textSecondary)
                    )
                }
            }
        } else {
            // Domains & .srs RuleSets
            item {
                GlassCard(padding = 14.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Обход РФ-сайтов и IP напрямую", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                            Text("Домены .ru/.рф + базы geosite-category-ru и geoip-ru", fontSize = 11.sp, color = p.textSecondary)
                        }
                        GlassToggle(
                            checked = settings.routing.bypassRu,
                            onCheckedChange = { v -> onSaveSettings { it.copy(routing = it.routing.copy(bypassRu = v)) } }
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    for (tag in listOf(RuleSetManager.GEOSITE_RU_TAG, RuleSetManager.GEOIP_RU_TAG, RuleSetManager.ADBLOCK_TAG)) {
                        val ok = rulesetStatus[tag] == true
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("$tag.srs", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = p.textSecondary)
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = if (ok) p.accentText else p.textSecondary.copy(alpha = 0.35f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable(enabled = busyAction != "rulesets") { onUpdateRulesets() }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Download, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(15.dp))
                            Text(if (busyAction == "rulesets") "Загрузка..." else "Скачать / обновить базы .srs", fontSize = 12.sp, color = p.textPrimary)
                        }
                    }
                }
            }

            item {
                GlassCard(padding = 14.dp) {
                    Text("Всегда напрямую (по 1 домену на строку)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = directDomainsText,
                        onValueChange = { directDomainsText = it },
                        minLines = 3,
                        maxLines = 6,
                        shape = RoundedCornerShape(14.dp),
                        colors = tfColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("Всегда через VPN (приоритет выше РФ)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = proxyDomainsText,
                        onValueChange = { proxyDomainsText = it },
                        minLines = 3,
                        maxLines = 6,
                        shape = RoundedCornerShape(14.dp),
                        colors = tfColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.accent)
                            .clickable {
                                val d = directDomainsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                val pr = proxyDomainsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                                onSaveSettings {
                                    it.copy(routing = it.routing.copy(directDomains = d, proxyDomains = pr))
                                }
                            }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Сохранить и применить", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.accentFg)
                    }
                }
            }
        }
    }
}

private val appIconCache = LruCache<String, ImageBitmap>(180)

@Composable
private fun AppIconBadge(packageName: String) {
    val p = LocalPulsePalette.current
    val context = LocalContext.current
    var bitmap by remember(packageName) { mutableStateOf(appIconCache.get(packageName)) }

    LaunchedEffect(packageName) {
        if (bitmap == null) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val drawable = context.packageManager.getApplicationIcon(packageName)
                    drawable.toBitmap(width = 72, height = 72).asImageBitmap()
                }.getOrNull()
            }
            if (loaded != null) {
                appIconCache.put(packageName, loaded)
                bitmap = loaded
            }
        }
    }

    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(p.cardSubtle)
            .border(1.dp, p.border, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = null,
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
        } else {
            Icon(
                Icons.Rounded.Apps,
                contentDescription = null,
                tint = p.textSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
