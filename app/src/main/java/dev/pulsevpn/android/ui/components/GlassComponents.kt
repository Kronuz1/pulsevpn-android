package dev.pulsevpn.android.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.AltRoute
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.ui.theme.LocalPulsePalette
import dev.pulsevpn.android.ui.theme.countryCodeToFlag

@Composable
fun LiquidGlassBackdrop(content: @Composable BoxScope.() -> Unit) {
    val p = LocalPulsePalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.canvas)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(p.orb1, Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.08f),
                    radius = size.width * 0.85f
                ),
                radius = size.width * 0.85f,
                center = Offset(size.width * 0.22f, size.height * 0.08f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(p.orb2, Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.82f),
                    radius = size.width * 0.9f
                ),
                radius = size.width * 0.9f,
                center = Offset(size.width * 0.85f, size.height * 0.82f)
            )
        }
        content()
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    borderColor: Color? = null,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = LocalPulsePalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val rim = Brush.verticalGradient(
        colors = listOf(borderColor ?: p.specular.copy(alpha = 0.45f), borderColor ?: p.border)
    )
    Column(
        modifier = modifier
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(p.cardBg.copy(alpha = (p.cardBg.alpha * 1.25f).coerceAtMost(0.95f)), p.cardBg)
                )
            )
            .border(1.dp, rim, shape)
            .padding(padding),
        content = content
    )
}

@Composable
fun GlassHeroCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = LocalPulsePalette.current
    val shape = RoundedCornerShape(26.dp)
    val borderBrush = Brush.verticalGradient(
        colors = if (highlighted) {
            listOf(p.accentBorder, p.border)
        } else {
            listOf(p.specular.copy(alpha = 0.55f), p.border)
        }
    )
    Column(
        modifier = modifier
            .clip(shape)
            .background(Brush.linearGradient(listOf(p.heroTop, p.heroBottom)))
            .border(1.dp, borderBrush, shape)
            .padding(18.dp),
        content = content
    )
}

@Composable
fun GlassToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalPulsePalette.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) p.accent else p.cardSubtle,
        animationSpec = tween(220),
        label = "track"
    )
    val knobColor by animateColorAsState(
        targetValue = if (checked) p.accentFg else p.textPrimary.copy(alpha = 0.7f),
        animationSpec = tween(220),
        label = "knob"
    )
    val offsetX by animateDpAsState(
        targetValue = if (checked) 21.dp else 3.dp,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "offset"
    )

    Box(
        modifier = modifier
            .size(width = 44.dp, height = 25.dp)
            .clip(CircleShape)
            .background(trackColor)
            .border(1.dp, if (checked) Color.Transparent else p.border, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = offsetX)
                .size(19.dp)
                .clip(CircleShape)
                .background(knobColor)
        )
    }
}

@Composable
fun CountryBadge(code: String?, size: Dp = 32.dp) {
    val p = LocalPulsePalette.current
    val flag = countryCodeToFlag(code)
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(p.cardSubtle)
            .border(1.dp, p.border, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = flag ?: code ?: "??",
            fontSize = if (size >= 34.dp) 15.sp else 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = p.textPrimary
        )
    }
}

@Composable
fun ProtocolChip(protocol: Protocol) {
    val p = LocalPulsePalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(p.cardSubtle)
            .border(1.dp, p.border, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = protocol.label,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = p.textSecondary
        )
    }
}

enum class BottomTab(val label: String, val icon: ImageVector) {
    HOME("Главная", Icons.Rounded.Home),
    SERVERS("Серверы", Icons.Rounded.Dns),
    ROUTING("Маршруты", Icons.Rounded.AltRoute),
    LOGS("Логи", Icons.Rounded.ShowChart),
    SETTINGS("Настройки", Icons.Rounded.Settings)
}

@Composable
fun FloatingBottomNavBar(
    selected: BottomTab,
    onSelect: (BottomTab) -> Unit
) {
    val p = LocalPulsePalette.current
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .clip(shape)
                .background(p.cardStrong)
                .border(
                    1.dp,
                    Brush.verticalGradient(listOf(p.specular.copy(alpha = 0.5f), p.border)),
                    shape
                )
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            for (tab in BottomTab.entries) {
                val active = tab == selected
                val bgColor by animateColorAsState(
                    if (active) p.accent else Color.Transparent,
                    tween(200),
                    label = "tabBg"
                )
                val iconColor by animateColorAsState(
                    if (active) p.accentFg else p.textSecondary,
                    tween(200),
                    label = "tabIc"
                )
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(bgColor)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(tab) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = iconColor,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }
        }
    }
}
