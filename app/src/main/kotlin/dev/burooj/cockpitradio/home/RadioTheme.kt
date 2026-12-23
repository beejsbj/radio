@file:Suppress("FunctionNaming", "MagicNumber")

package dev.burooj.cockpitradio.home

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Studio Lavender (light) and Night Cockpit (dark): Threebot's warmth on Material 3 Expressive. */
private val RadioLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF4F46C8),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFE6E0FF),
        onPrimaryContainer = Color(0xFF1D1160),
        secondary = Color(0xFF5C5778),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFEAE5FA),
        onSecondaryContainer = Color(0xFF1D1160),
        tertiary = Color(0xFF7C4DFF),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFEDE7FF),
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
        outlineVariant = Color(0x241B1830),
        surfaceBright = Color(0xFFFFFFFF),
        surfaceDim = Color(0xFFEAE5FA),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFF2F0FB),
        surfaceContainerHigh = Color(0xFFEAE5FA),
        surfaceContainerHighest = Color(0xFFE2DBFA),
        inverseSurface = Color(0xFF1B1830),
        inverseOnSurface = Color(0xFFF9F8FD),
        inversePrimary = Color(0xFFA97EFE),
    )

private val RadioDarkColorScheme =
    darkColorScheme(
        primary = Color(0xFFA97EFE),
        onPrimary = Color(0xFF0E0B1A),
        primaryContainer = Color(0xFF3B2A6E),
        onPrimaryContainer = Color(0xFFF5F3FF),
        secondary = Color(0xFFA7A1C2),
        onSecondary = Color(0xFF0E0B1A),
        secondaryContainer = Color(0xFF242138),
        onSecondaryContainer = Color(0xFFF5F3FF),
        tertiary = Color(0xFFC4B5FD),
        onTertiary = Color(0xFF171033),
        tertiaryContainer = Color(0xFF2D2352),
        onTertiaryContainer = Color(0xFFF5F3FF),
        error = Color(0xFFFB7185),
        onError = Color(0xFF1A060B),
        errorContainer = Color(0xFF3D1420),
        onErrorContainer = Color(0xFFFFD9DF),
        background = Color(0xFF07070C),
        onBackground = Color(0xFFF5F3FF),
        surface = Color(0xFF07070C),
        onSurface = Color(0xFFF5F3FF),
        surfaceVariant = Color(0xFF1B192B),
        onSurfaceVariant = Color(0xFFA7A1C2),
        surfaceTint = Color(0xFFA97EFE),
        outline = Color(0xFF75708F),
        outlineVariant = Color(0x28F5F3FF),
        surfaceBright = Color(0xFF242138),
        surfaceDim = Color(0xFF07070C),
        surfaceContainerLowest = Color(0xFF07070C),
        surfaceContainerLow = Color(0xFF12111D),
        surfaceContainer = Color(0xFF161524),
        surfaceContainerHigh = Color(0xFF1E1B30),
        surfaceContainerHighest = Color(0xFF282440),
        inverseSurface = Color(0xFFF5F3FF),
        inverseOnSurface = Color(0xFF12111D),
        inversePrimary = Color(0xFF4F46C8),
    )

@Immutable
data class RadioAccents(
    val live: Color,
    val liveContainer: Color,
    val ok: Color,
    val okContainer: Color,
    val orbEye: Color,
)

private val LightAccents =
    RadioAccents(
        live = Color(0xFFB45309),
        liveContainer = Color(0xFFFEF3C7),
        ok = Color(0xFF148653),
        okContainer = Color(0xFFE3F7ED),
        orbEye = Color(0xFF1D1160),
    )

private val DarkAccents =
    RadioAccents(
        live = Color(0xFFFBBF24),
        liveContainer = Color(0xFF332609),
        ok = Color(0xFF34D399),
        okContainer = Color(0xFF0D2E22),
        orbEye = Color(0xFF0E0B1A),
    )

val LocalRadioAccents = staticCompositionLocalOf { LightAccents }

val RadioShapes =
    Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(18.dp),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(32.dp),
    )

private val RadioTypography =
    Typography().run {
        copy(
            headlineMedium = headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
            headlineSmall = headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.25).sp),
            titleLarge = titleLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
            titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
            titleSmall = titleSmall.copy(fontWeight = FontWeight.SemiBold),
            bodyLarge = bodyLarge.copy(fontSize = 16.sp, lineHeight = 23.sp),
            bodyMedium = bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp),
            labelLarge = labelLarge.copy(fontWeight = FontWeight.SemiBold),
        )
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RadioTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalRadioAccents provides if (darkTheme) DarkAccents else LightAccents) {
        MaterialExpressiveTheme(
            colorScheme = if (darkTheme) RadioDarkColorScheme else RadioLightColorScheme,
            motionScheme = MotionScheme.expressive(),
            shapes = RadioShapes,
            typography = RadioTypography,
            content = content,
        )
    }
}
