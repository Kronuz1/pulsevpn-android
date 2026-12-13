package dev.pulsevpn.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.pulsevpn.android.model.AccentTheme

data class PulsePalette(
    val isDark: Boolean,
    val canvas: Color,
    val cardBg: Color,
    val cardStrong: Color,
    val cardSubtle: Color,
    val heroTop: Color,
    val heroBottom: Color,
    val border: Color,
    val specular: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val accentFg: Color,
    val accentText: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val orb1: Color,
    val orb2: Color,
    val danger: Color = Color(0xFFF43F5E),
    val warn: Color = Color(0xFFF59E0B)
)

val LocalPulsePalette = staticCompositionLocalOf { buildPulsePalette(true, AccentTheme.MONO) }

fun accentSwatchColor(theme: AccentTheme, dark: Boolean): Color = when (theme) {
    AccentTheme.MONO -> if (dark) Color(0xFFF4F4F5) else Color(0xFF18181B)
    AccentTheme.MINT -> Color(0xFF18E0B0)
    AccentTheme.ICE -> Color(0xFF38BDF8)
    AccentTheme.IRIS -> Color(0xFFA78BFA)
    AccentTheme.AMBER -> Color(0xFFF59E0B)
    AccentTheme.CORAL -> Color(0xFFFB7185)
}

fun buildPulsePalette(isDark: Boolean, accentTheme: AccentTheme): PulsePalette {
    val accent = accentSwatchColor(accentTheme, isDark)
    val accentFg = when (accentTheme) {
        AccentTheme.MONO -> if (isDark) Color(0xFF09090B) else Color(0xFFFFFFFF)
        else -> Color(0xFF090C0E)
    }
    val accentText = when (accentTheme) {
        AccentTheme.MONO -> if (isDark) Color(0xFFF4F4F5) else Color(0xFF16181B)
        AccentTheme.MINT -> if (isDark) Color(0xFF18E0B0) else Color(0xFF0C9A77)
        AccentTheme.ICE -> if (isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        AccentTheme.IRIS -> if (isDark) Color(0xFFC4B5FD) else Color(0xFF7C3AED)
        AccentTheme.AMBER -> if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
        AccentTheme.CORAL -> if (isDark) Color(0xFFFDA4AF) else Color(0xFFE11D48)
    }

    return if (isDark) {
        PulsePalette(
            isDark = true,
            canvas = Color(0xFF07080A),
            cardBg = Color(0x0FFFFFFF),
            cardStrong = Color(0xE614161A),
            cardSubtle = Color(0x12FFFFFF),
            heroTop = Color(0x18FFFFFF),
            heroBottom = Color(0x08FFFFFF),
            border = Color(0x1EFFFFFF),
            specular = Color(0x36FFFFFF),
            textPrimary = Color(0xFFF4F5F7),
            textSecondary = Color(0xFF8E959E),
            accent = accent,
            accentFg = accentFg,
            accentText = accentText,
            accentSoft = accent.copy(alpha = 0.14f),
            accentBorder = accent.copy(alpha = 0.36f),
            orb1 = Color(0x14FFFFFF),
            orb2 = if (accentTheme == AccentTheme.MONO) Color(0x0FA0AAB9) else accent.copy(alpha = 0.11f)
        )
    } else {
        PulsePalette(
            isDark = false,
            canvas = Color(0xFFE9ECEF),
            cardBg = Color(0xA8FFFFFF),
            cardStrong = Color(0xEBFFFFFF),
            cardSubtle = Color(0x0E0F1216),
            heroTop = Color(0xD8FFFFFF),
            heroBottom = Color(0xA6F2F5F8),
            border = Color(0x1C0F1216),
            specular = Color(0xE6FFFFFF),
            textPrimary = Color(0xFF111315),
            textSecondary = Color(0xFF5E6670),
            accent = accent,
            accentFg = accentFg,
            accentText = accentText,
            accentSoft = accent.copy(alpha = 0.12f),
            accentBorder = accent.copy(alpha = 0.30f),
            orb1 = Color(0xCCFFFFFF),
            orb2 = if (accentTheme == AccentTheme.MONO) Color(0x88BCC6D2) else accent.copy(alpha = 0.18f)
        )
    }
}

@Composable
fun PulseVpnTheme(
    darkTheme: Boolean,
    accentTheme: AccentTheme,
    content: @Composable () -> Unit
) {
    val palette = buildPulsePalette(darkTheme, accentTheme)
    val m3Scheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFg,
            background = palette.canvas,
            surface = palette.cardStrong,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFg,
            background = palette.canvas,
            surface = palette.cardStrong,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    }

    CompositionLocalProvider(LocalPulsePalette provides palette) {
        MaterialTheme(colorScheme = m3Scheme, content = content)
    }
}

fun formatDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return "%02d:%02d:%02d".format(h, m, sec)
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var idx = 0
    var v = bytes.toDouble()
    while (v >= 1024.0 && idx < units.lastIndex) {
        v /= 1024.0
        idx++
    }
    return if (v >= 100) "%.0f %s".format(v, units[idx])
    else if (v >= 10) "%.1f %s".format(v, units[idx])
    else "%.2f %s".format(v, units[idx])
}

fun formatSpeed(bps: Long): String = "${formatBytes(bps)}/s"

fun countryCodeToFlag(code: String?): String? {
    if (code == null || code.length != 2) return null
    val up = code.uppercase()
    val a = up[0].code
    val b = up[1].code
    if (a !in 65..90 || b !in 65..90) return null
    return String(intArrayOf(0x1F1E6 + (a - 65), 0x1F1E6 + (b - 65)), 0, 2)
}

fun latencyColor(ms: Int?, palette: PulsePalette): Color = when {
    ms == null -> palette.textSecondary
    ms < 150 -> palette.accentText
    ms < 280 -> palette.warn
    else -> palette.danger
}
