package dev.pulsevpn.android.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import dev.pulsevpn.android.BuildConfig
import dev.pulsevpn.android.engine.ServiceChecker
import dev.pulsevpn.android.engine.UpdateInfo
import dev.pulsevpn.android.model.AccentTheme
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.DnsMode
import dev.pulsevpn.android.ui.components.GlassCard
import dev.pulsevpn.android.ui.components.GlassToggle
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.accentSwatchColor
import dev.pulsevpn.android.ui.theme.countryCodeToFlag
import dev.pulsevpn.android.util.DeviceIdentity

@Composable
fun SettingsScreen(
    settings: AppSettings,
    lastConfigJson: String,
    updateInfo: UpdateInfo?,
    busyAction: String?,
    defaultDeviceHwid: String,
    deviceLabel: String,
    onUpdateSettings: (reconnectIfActive: Boolean, (AppSettings) -> AppSettings) -> Unit,
    onSelectAccent: (AccentTheme) -> Unit,
    onToggleDarkTheme: () -> Unit,
    onResetCooldowns: () -> Unit,
    onExportProfile: (includeSubs: Boolean) -> Unit,
    onImportProfile: (includeSubs: Boolean) -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalPulsePalette.current
    val clipboard = LocalClipboardManager.current
    var directDnsText by remember(settings.directDns) { mutableStateOf(settings.directDns) }
    var remoteDnsText by remember(settings.remoteDns) { mutableStateOf(settings.remoteDns) }
    var customHwidText by remember(settings.customHwid) { mutableStateOf(settings.customHwid) }
    var includeSubsInProfile by remember { mutableStateOf(false) }
    var showConfigJson by remember { mutableStateOf(false) }
    val effectiveHwid = DeviceIdentity.sanitizeCustomHwid(settings.customHwid).ifEmpty { defaultDeviceHwid }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Настройки", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
        }

        // 1. Внешний вид (Liquid Glass + 6 акцентов)
        item {
            GlassCard {
                Text("Внешний вид", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Тёмное стекло", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text(
                            if (settings.darkTheme) "Тёмный монохромный Liquid Glass" else "Светлое матовое стекло",
                            fontSize = 11.sp,
                            color = p.textSecondary
                        )
                    }
                    GlassToggle(checked = settings.darkTheme, onCheckedChange = { onToggleDarkTheme() })
                }

                Spacer(Modifier.height(14.dp))
                Text("Акцентный цвет", fontSize = 12.sp, color = p.textSecondary)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    for (acc in AccentTheme.entries) {
                        val active = settings.accentColor == acc.id
                        val swatch = accentSwatchColor(acc, p.isDark)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) p.accentSoft else p.cardSubtle)
                                .border(1.dp, if (active) p.accentBorder else p.border, RoundedCornerShape(14.dp))
                                .clickable { onSelectAccent(acc) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .border(1.dp, p.border, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (active) {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = if (acc == AccentTheme.MONO && !p.isDark) Color.White else Color(0xFF09090B),
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                acc.label,
                                fontSize = 10.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) p.textPrimary else p.textSecondary
                            )
                        }
                    }
                }
            }
        }

        // 2. Автовыбор и экономия батареи
        item {
            GlassCard {
                Text("Автовыбор и батарея", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Spacer(Modifier.height(10.dp))

                StepperRow(
                    title = "Размер пула Топ-N",
                    subtitle = "Сколько лучших узлов держать наготове",
                    valueText = "${settings.autoSelect.poolSize}",
                    onMinus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(poolSize = (s.autoSelect.poolSize - 5).coerceAtLeast(10)))
                        }
                    },
                    onPlus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(poolSize = (s.autoSelect.poolSize + 5).coerceAtMost(50)))
                        }
                    }
                )

                Spacer(Modifier.height(10.dp))
                StepperRow(
                    title = "Интервал проверки пула",
                    subtitle = "Частота мониторинга качества узлов",
                    valueText = "${settings.autoSelect.checkIntervalSecs} с",
                    onMinus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(checkIntervalSecs = (s.autoSelect.checkIntervalSecs - 10).coerceAtLeast(15)))
                        }
                    },
                    onPlus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(checkIntervalSecs = (s.autoSelect.checkIntervalSecs + 10).coerceAtMost(180)))
                        }
                    }
                )

                Spacer(Modifier.height(10.dp))
                StepperRow(
                    title = "Порог гистерезиса",
                    subtitle = "Защита от частых прыжков между узлами",
                    valueText = "${settings.autoSelect.hysteresisMs} ms",
                    onMinus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(hysteresisMs = (s.autoSelect.hysteresisMs - 20).coerceAtLeast(20)))
                        }
                    },
                    onPlus = {
                        onUpdateSettings(false) { s ->
                            s.copy(autoSelect = s.autoSelect.copy(hysteresisMs = (s.autoSelect.hysteresisMs + 20).coerceAtMost(250)))
                        }
                    }
                )

                Spacer(Modifier.height(10.dp))
                StepperRow(
                    title = "Автообновление подписок",
                    subtitle = "Фоновое обновление устаревших подписок",
                    valueText = "${settings.subAutoUpdateHours} ч",
                    onMinus = {
                        onUpdateSettings(false) { s ->
                            s.copy(subAutoUpdateHours = (s.subAutoUpdateHours - 2).coerceAtLeast(1))
                        }
                    },
                    onPlus = {
                        onUpdateSettings(false) { s ->
                            s.copy(subAutoUpdateHours = (s.subAutoUpdateHours + 2).coerceAtMost(48))
                        }
                    }
                )

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Реже проверять пул при выкл. экране", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text("Экономит заряд; активный узел всё равно проверяется каждые 15 с", fontSize = 11.sp, color = p.textSecondary)
                    }
                    GlassToggle(
                        checked = settings.autoSelect.pauseOnScreenOff,
                        onCheckedChange = { v ->
                            onUpdateSettings(false) { it.copy(autoSelect = it.autoSelect.copy(pauseOnScreenOff = v)) }
                        }
                    )
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Проверка сервисов в автовыборе", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text("Выбирать ноды, где реально открываются выбранные сервисы", fontSize = 11.sp, color = p.textSecondary)
                    }
                    GlassToggle(
                        checked = settings.autoSelect.serviceCheckEnabled,
                        onCheckedChange = { v ->
                            onUpdateSettings(false) { it.copy(autoSelect = it.autoSelect.copy(serviceCheckEnabled = v)) }
                        }
                    )
                }

                if (settings.autoSelect.serviceCheckEnabled) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (svc in ServiceChecker.allServices) {
                            val selected = settings.autoSelect.requiredServices.any { it.equals(svc.id, true) }
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (selected) p.accentSoft else p.cardSubtle)
                                    .border(1.dp, if (selected) p.accentBorder else p.border, CircleShape)
                                    .clickable {
                                        onUpdateSettings(false) { s ->
                                            val next = s.autoSelect.requiredServices.toMutableList()
                                            if (selected) next.removeAll { it.equals(svc.id, true) } else next.add(svc.id)
                                            s.copy(autoSelect = s.autoSelect.copy(requiredServices = next))
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = if (selected) "✓ ${svc.label}" else svc.label,
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) p.accentText else p.textSecondary,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Preferred countries for Auto-Select
                Spacer(Modifier.height(14.dp))
                Text("Предпочитаемые страны (приоритет в пуле)", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                Spacer(Modifier.height(6.dp))
                val prefPool = listOf("DE", "NL", "FI", "PL", "SE", "GB", "CH", "AT", "FR", "EE", "LV", "TR", "US", "SG", "JP")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (cc in prefPool) {
                        val active = settings.autoSelect.preferredCountries.any { it.equals(cc, true) }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) p.accentSoft else p.cardSubtle)
                                .border(1.dp, if (active) p.accentBorder else p.border, CircleShape)
                                .clickable {
                                    onUpdateSettings(false) { s ->
                                        val next = s.autoSelect.preferredCountries.toMutableList()
                                        if (active) next.removeAll { it.equals(cc, true) } else next.add(cc)
                                        s.copy(autoSelect = s.autoSelect.copy(preferredCountries = next))
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                "${countryCodeToFlag(cc) ?: ""} $cc",
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) p.accentText else p.textSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Excluded countries for Auto-Select
                Spacer(Modifier.height(12.dp))
                Text("Исключить страны из автовыбора", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                Spacer(Modifier.height(6.dp))
                val exclPool = listOf("RU", "CN", "US", "IR", "BY", "HK", "TR", "BR", "IN", "AU")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (cc in exclPool) {
                        val active = settings.autoSelect.excludedCountries.any { it.equals(cc, true) }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) p.danger.copy(alpha = 0.16f) else p.cardSubtle)
                                .border(1.dp, if (active) p.danger.copy(alpha = 0.5f) else p.border, CircleShape)
                                .clickable {
                                    onUpdateSettings(false) { s ->
                                        val next = s.autoSelect.excludedCountries.toMutableList()
                                        if (active) next.removeAll { it.equals(cc, true) } else next.add(cc)
                                        s.copy(autoSelect = s.autoSelect.copy(excludedCountries = next))
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                "${countryCodeToFlag(cc) ?: ""} $cc",
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) p.danger else p.textSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(p.cardSubtle)
                        .border(1.dp, p.border, CircleShape)
                        .clickable { onResetCooldowns() }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Сбросить cooldown узлов",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = p.textPrimary,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // 3. DNS и защита
        item {
            GlassCard {
                Text("DNS и защита", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(p.cardSubtle)
                        .border(1.dp, p.border, CircleShape)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val modes = listOf(DnsMode.FAKEIP to "FakeIP", DnsMode.REALIP to "RealIP")
                    for ((mode, label) in modes) {
                        val active = settings.dnsMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(if (active) p.accent else Color.Transparent)
                                .clickable {
                                    onUpdateSettings(true) { it.copy(dnsMode = mode) }
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (active) p.accentFg else p.textSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = p.accent,
                    unfocusedBorderColor = p.border,
                    focusedTextColor = p.textPrimary,
                    unfocusedTextColor = p.textPrimary,
                    cursorColor = p.accent
                )
                OutlinedTextField(
                    value = directDnsText,
                    onValueChange = { directDnsText = it },
                    label = { Text("Прямой DNS (для РФ)", fontSize = 11.sp, color = p.textSecondary) },
                    singleLine = true,
                    colors = fieldColors,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = remoteDnsText,
                    onValueChange = { remoteDnsText = it },
                    label = { Text("Удалённый DoH / DoT DNS (через VPN)", fontSize = 11.sp, color = p.textSecondary) },
                    singleLine = true,
                    colors = fieldColors,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                if (directDnsText.trim() != settings.directDns || remoteDnsText.trim() != settings.remoteDns) {
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(p.accent)
                            .clickable {
                                val d = directDnsText.trim().ifBlank { "77.88.8.8" }
                                val r = remoteDnsText.trim().ifBlank { "https://1.1.1.1/dns-query" }
                                onUpdateSettings(true) { it.copy(directDns = d, remoteDns = r) }
                            }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Применить DNS", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.accentFg)
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Блокировка утечек IPv6", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text("Предпочитать IPv4, чтобы избежать утечек провайдера", fontSize = 11.sp, color = p.textSecondary)
                    }
                    GlassToggle(
                        checked = settings.blockIpv6Leaks,
                        onCheckedChange = { v -> onUpdateSettings(true) { it.copy(blockIpv6Leaks = v) } }
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("AdBlock через DNS", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text("Режет рекламу и трекеры по базе geosite-ads", fontSize = 11.sp, color = p.textSecondary)
                    }
                    GlassToggle(
                        checked = settings.adblockEnabled,
                        onCheckedChange = { v -> onUpdateSettings(true) { it.copy(adblockEnabled = v) } }
                    )
                }
            }
        }

        // 3.5. Подписки и HWID устройства (Remnawave / Happ / device limit)
        item {
            GlassCard {
                Text("HWID устройства (подписки)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Передаёт заголовки x-hwid, x-device-os, x-ver-os и x-device-model при обновлении подписок с привязкой к устройству.",
                    fontSize = 11.sp,
                    color = p.textSecondary
                )
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Передавать HWID устройства", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        Text(deviceLabel, fontSize = 11.sp, color = p.textSecondary)
                    }
                    GlassToggle(
                        checked = settings.sendDeviceHwid,
                        onCheckedChange = { v -> onUpdateSettings(false) { it.copy(sendDeviceHwid = v) } }
                    )
                }

                if (settings.sendDeviceHwid) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(12.dp))
                            .clickable {
                                clipboard.setText(AnnotatedString(effectiveHwid))
                                onToast("HWID скопирован: $effectiveHwid")
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                if (settings.customHwid.isNotBlank()) "Активный HWID (свой)" else "Активный HWID (авто)",
                                fontSize = 10.sp,
                                color = p.textSecondary
                            )
                            Text(
                                effectiveHwid,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                color = p.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = "Копировать HWID",
                            tint = p.accentText,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = customHwidText,
                        onValueChange = { customHwidText = it.take(36) },
                        label = { Text("Свой HWID (оставьте пустым для авто)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = p.textPrimary,
                            unfocusedTextColor = p.textPrimary,
                            focusedBorderColor = p.accent,
                            unfocusedBorderColor = p.border
                        )
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(CircleShape)
                                .background(p.accentSoft)
                                .border(1.dp, p.accentBorder, CircleShape)
                                .clickable {
                                    val clean = DeviceIdentity.sanitizeCustomHwid(customHwidText)
                                    customHwidText = clean
                                    onUpdateSettings(false) { it.copy(customHwid = clean) }
                                    onToast(if (clean.isEmpty()) "Используется авто HWID" else "HWID сохранён")
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Сохранить HWID", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = p.accentText)
                        }
                        if (settings.customHwid.isNotBlank() || customHwidText.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(p.cardSubtle)
                                    .border(1.dp, p.border, CircleShape)
                                    .clickable {
                                        customHwidText = ""
                                        onUpdateSettings(false) { it.copy(customHwid = "") }
                                        onToast("Сброшено на авто HWID")
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Авто", fontSize = 12.sp, color = p.textSecondary)
                            }
                        }
                    }
                }
            }
        }

        // 4. Экспорт / Импорт профиля (.json)
        item {
            GlassCard {
                Text("Профиль (.json)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Сохраните настройки, маршруты и подписки в файл для переноса или резервной копии.",
                    fontSize = 11.sp,
                    color = p.textSecondary
                )
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Включать список подписок",
                        fontSize = 12.sp,
                        color = p.textPrimary,
                        modifier = Modifier.weight(1f).padding(end = 10.dp)
                    )
                    GlassToggle(checked = includeSubsInProfile, onCheckedChange = { includeSubsInProfile = it })
                }

                if (includeSubsInProfile) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Внимание: файл будет содержать URL подписок (токены доступа) в открытом виде.",
                        fontSize = 11.sp,
                        color = p.danger
                    )
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable { onExportProfile(includeSubsInProfile) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Upload, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(16.dp))
                            Text("Экспорт", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable { onImportProfile(includeSubsInProfile) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Download, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(16.dp))
                            Text("Импорт", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
                        }
                    }
                }
            }
        }

        // 5. Ядро, обновления и отладка конфига
        item {
            GlassCard {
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
                            "PulseVPN v${BuildConfig.VERSION_NAME}",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "sing-box 1.14.9 · hev-socks5-tunnel 2.21.0",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, CircleShape)
                            .clickable { showConfigJson = !showConfigJson }
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Code, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(14.dp))
                            Text(
                                if (showConfigJson) "Скрыть" else "Конфиг",
                                fontSize = 11.sp,
                                color = p.textPrimary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(p.cardSubtle)
                        .border(1.dp, p.border, CircleShape)
                        .clickable(enabled = busyAction != "update") { onCheckUpdates() }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, tint = p.textPrimary, modifier = Modifier.size(15.dp))
                        Text(
                            if (busyAction == "update") "Проверка GitHub Releases..." else "Проверить обновления",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.textPrimary,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                if (updateInfo != null) {
                    Spacer(Modifier.height(10.dp))
                    if (updateInfo.hasUpdate) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(p.accentSoft)
                                .border(1.dp, p.accentBorder, RoundedCornerShape(14.dp))
                                .padding(12.dp)
                        ) {
                            Text(
                                "Доступно обновление v${updateInfo.latestVersion}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.accentText
                            )
                            if (updateInfo.notes.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    updateInfo.notes.take(220),
                                    fontSize = 11.sp,
                                    color = p.textSecondary
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(CircleShape)
                                    .background(p.accent)
                                    .clickable { onOpenUrl(updateInfo.apkDownloadUrl ?: updateInfo.releaseUrl) }
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Icons.Rounded.SystemUpdate, contentDescription = null, tint = p.accentFg, modifier = Modifier.size(15.dp))
                                    Text(
                                        "Скачать APK v${updateInfo.latestVersion}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = p.accentFg,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            "Установлена актуальная версия v${updateInfo.currentVersion}.",
                            fontSize = 11.sp,
                            color = p.textSecondary
                        )
                    }
                }

                if (showConfigJson) {
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.cardSubtle)
                            .border(1.dp, p.border, RoundedCornerShape(12.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            text = lastConfigJson.ifBlank { "Конфиг появится после первого подключения." },
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = p.textSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepperRow(
    title: String,
    subtitle: String,
    valueText: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    val p = LocalPulsePalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textPrimary)
            Text(subtitle, fontSize = 11.sp, color = p.textSecondary)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(CircleShape)
                .background(p.cardSubtle)
                .border(1.dp, p.border, CircleShape)
                .padding(horizontal = 4.dp, vertical = 3.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .clickable { onMinus() },
                contentAlignment = Alignment.Center
            ) {
                Text("−", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = p.textPrimary)
            }
            Text(
                valueText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = p.textPrimary
            )
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .clickable { onPlus() },
                contentAlignment = Alignment.Center
            ) {
                Text("+", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = p.textPrimary)
            }
        }
    }
}
