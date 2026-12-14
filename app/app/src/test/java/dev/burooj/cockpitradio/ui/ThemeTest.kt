package dev.burooj.cockpitradio.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The theme's own promises (T-269 wave 2, from the review of #49). */
class ThemeTest {
    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Test fun `every type slot, the emphasized ones too, is DM Sans`() {
        val t = RadioTypography
        val slots = mapOf(
            "displayLargeEmphasized" to t.displayLargeEmphasized, "displayMediumEmphasized" to t.displayMediumEmphasized,
            "displaySmallEmphasized" to t.displaySmallEmphasized, "headlineLargeEmphasized" to t.headlineLargeEmphasized,
            "headlineMediumEmphasized" to t.headlineMediumEmphasized, "headlineSmallEmphasized" to t.headlineSmallEmphasized,
            "titleLargeEmphasized" to t.titleLargeEmphasized, "titleMediumEmphasized" to t.titleMediumEmphasized,
            "titleSmallEmphasized" to t.titleSmallEmphasized, "bodyLargeEmphasized" to t.bodyLargeEmphasized,
            "bodyMediumEmphasized" to t.bodyMediumEmphasized, "bodySmallEmphasized" to t.bodySmallEmphasized,
            "labelLargeEmphasized" to t.labelLargeEmphasized, "labelMediumEmphasized" to t.labelMediumEmphasized,
            "labelSmallEmphasized" to t.labelSmallEmphasized,
            "bodyLarge" to t.bodyLarge, "titleLarge" to t.titleLarge, "labelSmall" to t.labelSmall,
        )
        slots.forEach { (name, style) -> assertEquals("$name's font", DmSans, style.fontFamily) }
    }

    @Test fun `a code block has a tone of its own, apart from the cards around it, in both palettes`() {
        for (dark in listOf(false, true)) {
            val scheme = radioColorScheme(dark)
            val code = radioExtras(dark).codeBackground
            assertNotEquals("code vs surfaceContainerLowest (dark=$dark)", scheme.surfaceContainerLowest, code)
            assertNotEquals("code vs surface (dark=$dark)", scheme.surface, code)
        }
    }
}
