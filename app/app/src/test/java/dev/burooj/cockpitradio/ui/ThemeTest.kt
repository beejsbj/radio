package dev.burooj.cockpitradio.ui

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import dev.burooj.cockpitradio.backend.Bot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    /**
     * T-288, criterion 2 (WCAG 1.4.11): Material 3 draws an unchecked switch, an outlined field and the work log's
     * chevron in `outline`, and those need 3:1 against whatever they sit on. It was a translucent 1.3:1 / 1.5:1.
     */
    @Test fun `outline reads at 3 to 1 against the page and every surface, in both palettes`() {
        for (dark in listOf(false, true)) {
            val scheme = radioColorScheme(dark)
            val surfaces = mapOf(
                "background" to scheme.background, "surface" to scheme.surface, "surfaceBright" to scheme.surfaceBright,
                "surfaceDim" to scheme.surfaceDim, "surfaceVariant" to scheme.surfaceVariant,
                "surfaceContainerLowest" to scheme.surfaceContainerLowest, "surfaceContainerLow" to scheme.surfaceContainerLow,
                "surfaceContainer" to scheme.surfaceContainer, "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                "surfaceContainerHighest" to scheme.surfaceContainerHighest,
            )
            surfaces.forEach { (name, behind) ->
                // Composited over the surface, so a translucent outline is judged by what it draws, not by its RGB.
                val c = contrast(scheme.outline.compositeOver(behind), behind)
                assertTrue("outline on $name (dark=$dark): $c", c >= 3.0f)
            }
        }
    }

    /** Bot colours a profile could carry: Threebot's names, the extremes, both pages, greys, and a ramp of hues and tones. */
    private val sweep: List<Pair<String, Color>> = buildList {
        listOf("red", "orange", "amber", "yellow", "green", "teal", "cyan", "blue", "purple", "violet", "pink", "magenta", "brown", "gray")
            .forEach { add(it to botColor(Bot("b", "B", null, it, null, false))) }
        add("white" to Color.White); add("black" to Color.Black)
        add("light page" to Color(0xFFF9F8FD)); add("dark page" to Color(0xFF07070C))
        listOf(0x22, 0x55, 0x80, 0xAA, 0xDD).forEach { add("grey $it" to Color(it, it, it)) }
        for (hue in 0 until 360 step 15) for (light in listOf(0.15f, 0.35f, 0.5f, 0.65f, 0.85f)) {
            add("hsl($hue, 90%, ${light})" to Color.hsl(hue.toFloat(), 0.9f, light))
        }
    }

    @Test fun `a bot's accent reads at 4_5 on every surface it can sit on, and its text reads on it, in both palettes`() {
        for (dark in listOf(false, true)) {
            val base = radioColorScheme(dark)
            val surfaces = mapOf(
                "surface" to base.surface, "surfaceContainerLowest" to base.surfaceContainerLowest,
                "surfaceContainerLow" to base.surfaceContainerLow, "surfaceContainer" to base.surfaceContainer,
                "surfaceContainerHigh" to base.surfaceContainerHigh, "surfaceContainerHighest" to base.surfaceContainerHighest,
            )
            for ((name, colour) in sweep) {
                val scheme = base.withAccent(colour)
                surfaces.forEach { (surface, behind) ->
                    val c = contrast(scheme.primary, behind)
                    assertTrue("$name on $surface (dark=$dark): $c", c >= 4.5f)
                }
                val on = contrast(scheme.onPrimary, scheme.primary)
                assertTrue("text on $name (dark=$dark): $on", on >= 4.5f)
            }
        }
    }

    @Test fun `a bot's face shows against the page and the list row, whatever its colour, in both palettes`() {
        for (dark in listOf(false, true)) {
            val scheme = radioColorScheme(dark)
            for ((name, colour) in sweep) {
                val fill = scheme.faceFill(colour)
                listOf("page" to scheme.surface, "row" to scheme.surfaceContainer).forEach { (where, behind) ->
                    val c = contrast(fill, behind)
                    assertTrue("$name face on the $where (dark=$dark): $c", c >= FACE_CONTRAST)
                }
            }
        }
    }

    @Test fun `Threebot's own colours are left as they are on a face`() {
        for (dark in listOf(false, true)) {
            val scheme = radioColorScheme(dark)
            sweep.take(14).forEach { (name, colour) -> assertEquals("$name (dark=$dark)", colour, scheme.faceFill(colour)) }
        }
    }
}
