package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/*
 * Radio's look (T-222), from the provisional design pick (docs/design/2026-12-13-directions/PICK.md):
 * one layout, two palettes as Material 3 colour roles. Studio Lavender is the light palette and Night
 * Cockpit the dark one, chosen by the system's dark mode. Every screen takes its colours from here,
 * so a re-pick is a token swap in this file only.
 *
 * Type is Material 3's own type scale (the mockups' Inter was a mock-up convenience, PICK.md #10).
 * Shape and motion are Material 3 Expressive: the expressive motion scheme, and the components'
 * own expressive shapes (morphing buttons, the loading indicator, MaterialShapes faces).
 */

/** Studio Lavender (01): Threebot's lavender. */
private val StudioLavender = lightColorScheme(
    primary = Color(0xFF4F46C8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6E0FF),
    onPrimaryContainer = Color(0xFF1D1160),
    secondary = Color(0xFF5C5778),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEAE5FA),
    onSecondaryContainer = Color(0xFF1D1160),
    tertiary = Color(0xFFA97EFE),
    onTertiary = Color(0xFF1B1830),
    tertiaryContainer = Color(0xFFEAE5FA),
    onTertiaryContainer = Color(0xFF1D1160),
    error = Color(0xFFD92D47),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEEBEF),
    onErrorContainer = Color(0xFF7A0F22),
    background = Color(0xFFF9F8FD),
    onBackground = Color(0xFF1B1830),
    surface = Color(0xFFF9F8FD),
    onSurface = Color(0xFF1B1830),
    surfaceVariant = Color(0xFFF2F0FB),
    onSurfaceVariant = Color(0xFF5C5778),
    surfaceTint = Color(0xFF4F46C8),
    outline = Color(0x241B1830),
    outlineVariant = Color(0x141B1830),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFEAE5FA),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF2F0FB),
    surfaceContainerHigh = Color(0xFFEAE5FA),
    surfaceContainerHighest = Color(0xFFE6E0FF),
    inverseSurface = Color(0xFF1B1830),
    inverseOnSurface = Color(0xFFF9F8FD),
    inversePrimary = Color(0xFFA97EFE),
)

/** Night Cockpit (03). */
private val NightCockpit = darkColorScheme(
    primary = Color(0xFFA97EFE),
    onPrimary = Color(0xFF07070C),
    primaryContainer = Color(0xFF3B2A6E),
    onPrimaryContainer = Color(0xFFF5F3FF),
    secondary = Color(0xFFA7A1C2),
    onSecondary = Color(0xFF07070C),
    secondaryContainer = Color(0xFF242138),
    onSecondaryContainer = Color(0xFFF5F3FF),
    tertiary = Color(0xFFA97EFE),
    onTertiary = Color(0xFF07070C),
    tertiaryContainer = Color(0xFF242138),
    onTertiaryContainer = Color(0xFFF5F3FF),
    error = Color(0xFFFB7185),
    onError = Color(0xFF07070C),
    errorContainer = Color(0x29FB7185),
    onErrorContainer = Color(0xFFFFD9DF),
    background = Color(0xFF07070C),
    onBackground = Color(0xFFF5F3FF),
    surface = Color(0xFF07070C),
    onSurface = Color(0xFFF5F3FF),
    surfaceVariant = Color(0xFF1B192B),
    onSurfaceVariant = Color(0xFFA7A1C2),
    surfaceTint = Color(0xFFA97EFE),
    outline = Color(0x29F5F3FF),
    outlineVariant = Color(0x17F5F3FF),
    surfaceBright = Color(0xFF242138),
    surfaceDim = Color(0xFF07070C),
    surfaceContainerLowest = Color(0xFF07070C),
    surfaceContainerLow = Color(0xFF12111D),
    surfaceContainer = Color(0xFF12111D),
    surfaceContainerHigh = Color(0xFF1B192B),
    surfaceContainerHighest = Color(0xFF242138),
    inverseSurface = Color(0xFFF5F3FF),
    inverseOnSurface = Color(0xFF12111D),
    inversePrimary = Color(0xFF4F46C8),
)

/**
 * Colours Material 3 has no role for. One meaning per colour (PICK.md): green is "gate open", amber is
 * "direct mode". The code block keeps one dark look in both palettes (Expressive Pulse's).
 */
@Immutable
data class RadioColors(
    val gateOpen: Color,
    val gateOpenContainer: Color,
    val directMode: Color,
    val directModeContainer: Color,
    val codeBackground: Color,
    val codeText: Color,
    val codeKeyword: Color,
    val codeString: Color,
    val codeComment: Color,
)

private val LavenderExtras = RadioColors(
    gateOpen = Color(0xFF148653), gateOpenContainer = Color(0xFFE3F7ED),
    directMode = Color(0xFFB45309), directModeContainer = Color(0xFFFEF3C7),
    codeBackground = Color(0xFF1B1533), codeText = Color(0xFFE9E2FF),
    codeKeyword = Color(0xFFC084FC), codeString = Color(0xFF6EE7B7), codeComment = Color(0xFF8A80AD),
)

private val NightExtras = RadioColors(
    gateOpen = Color(0xFF34D399), gateOpenContainer = Color(0x2934D399),
    directMode = Color(0xFFFBBF24), directModeContainer = Color(0x26FBBF24),
    codeBackground = Color(0xFF1B192B), codeText = Color(0xFFE9E2FF),
    codeKeyword = Color(0xFFC084FC), codeString = Color(0xFF6EE7B7), codeComment = Color(0xFF8A80AD),
)

val LocalRadioColors = staticCompositionLocalOf { LavenderExtras }

/** The palette for [dark]; screens read it through MaterialTheme.colorScheme, never directly. */
fun radioColorScheme(dark: Boolean): ColorScheme = if (dark) NightCockpit else StudioLavender

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RadioTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalRadioColors provides if (darkTheme) NightExtras else LavenderExtras) {
        MaterialExpressiveTheme(
            colorScheme = radioColorScheme(darkTheme),
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}

/** A bot's colour from the backend (`#rrggbb` or `hsl(h s% l%)`), or null. */
fun parseBotColor(value: String?): Color? {
    if (value.isNullOrBlank()) return null
    val v = value.trim()
    return runCatching {
        when {
            v.startsWith("#") && v.length == 7 -> Color(android.graphics.Color.parseColor(v))
            v.startsWith("hsl(") -> {
                val parts = v.removePrefix("hsl(").removeSuffix(")").replace(",", " ")
                    .split(" ").filter { it.isNotBlank() }.map { it.removeSuffix("%").toFloat() }
                Color.hsl(parts[0], parts[1] / 100f, parts[2] / 100f)
            }
            else -> null
        }
    }.getOrNull()
}
