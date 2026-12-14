// Values from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile/global.css (DM Sans and the type sizes)
//   apps/mobile/src/native/EnrichedMarkdownText.tsx (the code block's syntax colours)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
// Values from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   shared/avatar-color.mts (the contrast formula that tones a bot's colour)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.R

/*
 * Radio's look (T-222), from the provisional design pick (docs/design/2026-12-13-directions/PICK.md):
 * one layout, two palettes as Material 3 colour roles. Studio Lavender is the light palette and Night
 * Cockpit the dark one, chosen by the system's dark mode. Every screen takes its colours from here,
 * so a re-pick is a token swap in this file only.
 *
 * Type is DM Sans on Material 3's type scale, with the body at T3 Code's 16/23 (T-269, which overturns
 * PICK.md #10's plain Material 3 type). Shape and motion are Material 3 Expressive: the expressive motion scheme, and the components'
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
    outline = Color(0xFF807A9C),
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
    outline = Color(0xFF75708F),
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
 * "direct mode". The code block follows the palette (T-269): a soft lavender-grey panel in light, a dark one in dark,
 * with T3 Code's syntax colours for each.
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
    // A tone of its own (review of #49): white was the approval card's surfaceContainerLowest, told apart only by a hairline.
    codeBackground = Color(0xFFF1EFF7), codeText = Color(0xFF1B1830),
    codeKeyword = Color(0xFFCF222E), codeString = Color(0xFF0A3069), codeComment = Color(0xFF6E7781),
)

private val NightExtras = RadioColors(
    gateOpen = Color(0xFF34D399), gateOpenContainer = Color(0x2934D399),
    directMode = Color(0xFFFBBF24), directModeContainer = Color(0x26FBBF24),
    codeBackground = Color(0xFF12111D), codeText = Color(0xFFF5F3FF),
    codeKeyword = Color(0xFFFF7B72), codeString = Color(0xFFA5D6FF), codeComment = Color(0xFF8B949E),
)

val LocalRadioColors = staticCompositionLocalOf { LavenderExtras }

/** The extra colours for [dark], as [RadioTheme] provides them. */
internal fun radioExtras(dark: Boolean): RadioColors = if (dark) NightExtras else LavenderExtras

/** The palette for [dark]; screens read it through MaterialTheme.colorScheme, never directly. */
fun radioColorScheme(dark: Boolean): ColorScheme = if (dark) NightCockpit else StudioLavender

/**
 * DM Sans, the face T3 Code uses on Android: regular, medium, bold and italic (T-269). A semibold request
 * draws in bold, as T3 Code's own semibold does. The files and their licence are in res/font and
 * THIRD_PARTY_NOTICES.
 */
val DmSans = FontFamily(
    Font(R.font.dm_sans_regular, FontWeight.Normal),
    Font(R.font.dm_sans_medium, FontWeight.Medium),
    Font(R.font.dm_sans_bold, FontWeight.Bold),
    Font(R.font.dm_sans_italic, FontWeight.Normal, FontStyle.Italic),
)

private fun TextStyle.dmSans() = copy(fontFamily = DmSans)

/**
 * Material 3's scale in DM Sans; the body sizes are T3 Code's (text-base 16/23, text-sm 14/19). Expressive
 * emphasis (T-269 wave 2): display and headline sizes are bold and drawn a little tighter, titles are medium
 * or bold, so a screen's name and a bot's name carry weight while the body stays quiet.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal val RadioTypography = Typography().run {
    copy(
        // The emphasized slots too: Material 3 Expressive's components draw with them (review of #49).
        displayLargeEmphasized = displayLargeEmphasized.dmSans(), displayMediumEmphasized = displayMediumEmphasized.dmSans(),
        displaySmallEmphasized = displaySmallEmphasized.dmSans(), headlineLargeEmphasized = headlineLargeEmphasized.dmSans(),
        headlineMediumEmphasized = headlineMediumEmphasized.dmSans(), headlineSmallEmphasized = headlineSmallEmphasized.dmSans(),
        titleLargeEmphasized = titleLargeEmphasized.dmSans(), titleMediumEmphasized = titleMediumEmphasized.dmSans(),
        titleSmallEmphasized = titleSmallEmphasized.dmSans(), bodyLargeEmphasized = bodyLargeEmphasized.dmSans(),
        bodyMediumEmphasized = bodyMediumEmphasized.dmSans(), bodySmallEmphasized = bodySmallEmphasized.dmSans(),
        labelLargeEmphasized = labelLargeEmphasized.dmSans(), labelMediumEmphasized = labelMediumEmphasized.dmSans(),
        labelSmallEmphasized = labelSmallEmphasized.dmSans(),
        displayLarge = displayLarge.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
        displayMedium = displayMedium.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.75).sp),
        displaySmall = displaySmall.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineLarge = headlineLarge.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
        headlineMedium = headlineMedium.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.25).sp),
        headlineSmall = headlineSmall.dmSans().copy(fontWeight = FontWeight.Bold),
        titleLarge = titleLarge.dmSans().copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
        titleMedium = titleMedium.dmSans().copy(fontWeight = FontWeight.Medium),
        titleSmall = titleSmall.dmSans().copy(fontWeight = FontWeight.Medium),
        bodyLarge = bodyLarge.dmSans().copy(fontSize = 16.sp, lineHeight = 23.sp),
        bodyMedium = bodyMedium.dmSans().copy(fontSize = 14.sp, lineHeight = 19.sp),
        bodySmall = bodySmall.dmSans(),
        labelLarge = labelLarge.dmSans(), labelMedium = labelMedium.dmSans(), labelSmall = labelSmall.dmSans(),
    )
}

/**
 * Material 3 Expressive's shape scale, a step rounder than the baseline (T-269 wave 2): 20 dp for large is
 * the radius of Burooj's bubble, so cards, sheets and bubbles share one curve. The full-round shapes
 * (buttons, faces, the composer) come from the components and MaterialShapes.
 */
val RadioShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    largeIncreased = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
    extraExtraLarge = RoundedCornerShape(48.dp),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RadioTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalRadioColors provides radioExtras(darkTheme)) {
        MaterialExpressiveTheme(
            colorScheme = radioColorScheme(darkTheme),
            motionScheme = MotionScheme.expressive(),
            shapes = RadioShapes,
            typography = RadioTypography,
            content = content,
        )
    }
}

/**
 * The theme around one bot's conversation (T-269 wave 2): the palette's accent roles take the bot's own
 * colour, so its replies' links, bullets and quote bars, its buttons and its cards are in its colour, and
 * each conversation has its own identity at a glance. The colour is toned until it reads (contrast 4.5 on
 * every surface, and for text on it), so a pale or a dark bot colour stays legible in both palettes.
 *
 * Provisional: to go back to one accent for every bot, call `content()` instead of wrapping it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BotTheme(bot: Bot, content: @Composable () -> Unit) {
    val base = MaterialTheme.colorScheme
    val scheme = remember(base, bot.id, bot.color) { base.withAccent(botColor(bot)) }
    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
        content = content,
    )
}

/**
 * [this] palette with [accent] in the primary roles, toned until it reads at 4.5 on every surface the
 * palette has (the page, and the containers a list row or card sits on), and until white or near-black
 * text reads at 4.5 on it.
 */
fun ColorScheme.withAccent(accent: Color): ColorScheme {
    val dark = surface.luminance() < 0.5f
    val toward = if (dark) Color.White else Color.Black
    val behind = listOf(surface, surfaceContainerLowest, surfaceContainerLow, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest)
    fun onColour(c: Color) = if (contrast(Color.White, c) >= contrast(OnAccentDark, c)) Color.White else OnAccentDark
    fun reads(c: Color) = behind.all { contrast(c, it) >= 4.5f } && contrast(onColour(c), c) >= 4.5f
    var primary = accent
    var step = 0
    while (!reads(primary) && step < 50) primary = lerp(accent, toward, ++step * 0.02f)
    return copy(
        primary = primary,
        onPrimary = onColour(primary),
        primaryContainer = lerp(surface, accent, if (dark) 0.26f else 0.16f),
        onPrimaryContainer = onSurface,
        surfaceTint = primary,
        inversePrimary = lerp(accent, if (dark) Color.Black else Color.White, 0.3f),
    )
}

/** Text on a light accent: near-black rather than black, as the palette's own text is. */
private val OnAccentDark = Color(0xFF141414)

/**
 * A face's body in [color], toned only as far as it takes to stand apart from the page and the list row
 * ([FACE_CONTRAST]): a white or near-page bot on the light palette greys, a black one on the dark lifts.
 * Threebot's own colours already stand apart and are left as they are.
 */
fun ColorScheme.faceFill(color: Color): Color {
    val dark = surface.luminance() < 0.5f
    val toward = if (dark) Color.White else Color.Black
    val behind = listOf(surface, surfaceContainer)
    var fill = color
    var step = 0
    while (behind.any { contrast(fill, it) < FACE_CONTRAST } && step < 50) fill = lerp(color, toward, ++step * 0.02f)
    return fill
}

/** How far a face's body stands from the page and the list row: enough to see, low enough to leave Threebot's colours alone. */
const val FACE_CONTRAST = 1.5f

/** WCAG contrast ratio, 1 to 21 (Threebot's avatar-color.mts). */
fun contrast(a: Color, b: Color): Float {
    val x = a.luminance()
    val y = b.luminance()
    return (maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f)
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
