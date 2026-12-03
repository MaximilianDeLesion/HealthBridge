package io.github.maximiliandelesion.healthbridge.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Цвета HealthBridge 1.1 (S9): серый фон и белые карточки днём, чёрный фон ночью — в духе One UI.
 * Палитра своя и постоянная: динамические цвета Android её бы перекрасили. Шрифт — системный.
 */
@Immutable
data class HbColors(
    val bg: Color,
    val card: Color,
    val ink: Color,
    val sub: Color,
    val mute: Color,
    val line: Color,
    val chip: Color,
    val acc: Color,
    val accInk: Color,
    val accSoft: Color,
    val accText: Color,
    val ok: Color,
    val okSoft: Color,
    val warn: Color,
    val warnSoft: Color,
    val err: Color,
    val errSoft: Color,
    val nav: Color,
    val track: Color,
    val dark: Boolean,
)

val LightHb = HbColors(
    bg = Color(0xFFF3F4F7), card = Color(0xFFFFFFFF), ink = Color(0xFF121318), sub = Color(0xFF5C5F69),
    mute = Color(0xFF8A8D96), line = Color(0xFFE6E7EC), chip = Color(0xFFECEEF2), acc = Color(0xFF0A63C9),
    accInk = Color(0xFFFFFFFF), accSoft = Color(0xFFDDE9FA), accText = Color(0xFF0A4F9F), ok = Color(0xFF12804A),
    okSoft = Color(0xFFDCF2E5), warn = Color(0xFF9A5500), warnSoft = Color(0xFFFDEBD0), err = Color(0xFFC4283A),
    errSoft = Color(0xFFFBE1E4), nav = Color(0xFFFFFFFF), track = Color(0xFFC9CCD4), dark = false,
)

val DarkHb = HbColors(
    bg = Color(0xFF000000), card = Color(0xFF17181C), ink = Color(0xFFF1F2F5), sub = Color(0xFFA6A9B2),
    mute = Color(0xFF7C808A), line = Color(0xFF2A2C32), chip = Color(0xFF24262C), acc = Color(0xFF5EA6FF),
    accInk = Color(0xFF04182D), accSoft = Color(0xFF13263D), accText = Color(0xFF8CC0FF), ok = Color(0xFF52D18F),
    okSoft = Color(0xFF10281C), warn = Color(0xFFFFB658), warnSoft = Color(0xFF33240E), err = Color(0xFFFF6F7E),
    errSoft = Color(0xFF3B161B), nav = Color(0xFF0E0F12), track = Color(0xFF3A3D44), dark = true,
)

private val LocalHb = staticCompositionLocalOf { LightHb }

object Hb {
    val colors: HbColors
        @Composable @ReadOnlyComposable get() = LocalHb.current
}

private fun HbColors.scheme() = if (dark) darkColorScheme(
    primary = acc, onPrimary = accInk, primaryContainer = accSoft, onPrimaryContainer = accText,
    secondaryContainer = accSoft, onSecondaryContainer = accText,
    background = bg, onBackground = ink, surface = card, onSurface = ink, surfaceVariant = chip, onSurfaceVariant = sub,
    surfaceContainer = card, surfaceContainerHigh = card, surfaceContainerHighest = chip, surfaceContainerLow = card,
    surfaceContainerLowest = card, outline = track, outlineVariant = line, error = err, onError = accInk,
    errorContainer = errSoft, onErrorContainer = err, tertiary = warn,
) else lightColorScheme(
    primary = acc, onPrimary = accInk, primaryContainer = accSoft, onPrimaryContainer = accText,
    secondaryContainer = accSoft, onSecondaryContainer = accText,
    background = bg, onBackground = ink, surface = card, onSurface = ink, surfaceVariant = chip, onSurfaceVariant = sub,
    surfaceContainer = card, surfaceContainerHigh = card, surfaceContainerHighest = chip, surfaceContainerLow = card,
    surfaceContainerLowest = card, outline = track, outlineVariant = line, error = err, onError = accInk,
    errorContainer = errSoft, onErrorContainer = err, tertiary = warn,
)

/** Крупный заголовок One UI и остальные размеры (системный шрифт). */
object HbType {
    val hero = TextStyle(fontSize = 34.sp, lineHeight = 37.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp)
    val title = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold)
    val item = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium)
    val body = TextStyle(fontSize = 15.sp, lineHeight = 21.sp)
    val small = TextStyle(fontSize = 13.5.sp, lineHeight = 19.sp)
    val label = TextStyle(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
    val num = TextStyle(fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun HealthBridgeTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val hb = if (dark) DarkHb else LightHb
    CompositionLocalProvider(LocalHb provides hb) {
        MaterialTheme(colorScheme = hb.scheme(), typography = Typography(), content = content)
    }
}
