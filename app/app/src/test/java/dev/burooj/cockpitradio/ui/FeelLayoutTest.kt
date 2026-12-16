package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.feel.FeelChoice
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.settings.RadioSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * T-292 criterion 2, as semantics and pixels: the Feel page's choices are connected button groups, its sections are
 * `surfaceContainer` cards, and every row you can touch is at least 48 dp, at 1× and 1.3× font. The viewport is tall
 * enough that nothing is scrolled out of the layout, so every node's touch bounds are whole.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// T-299: 4000 dp, since its new section made the page at 1.3× taller than the old 3200 dp viewport.
@Config(sdk = [34], qualifiers = "w400dp-h4000dp-xhdpi")
class FeelLayoutTest {
    @get:Rule val compose = createComposeRule()

    private fun show(fontScale: Float, dark: Boolean = false) {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("t292-layout", Context.MODE_PRIVATE)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                RadioTheme(darkTheme = dark) { page(prefs) }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    @Composable
    private fun page(prefs: android.content.SharedPreferences) = FeelScreen(
        // Everything the page can show at once: the pause slider, the blocked-wake reason, the assistant block, the voice and cues sections.
        settings = FeelSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800, wakeListening = WakeListening.WithHeadset),
        onChange = {},
        onBack = {},
        assistantHeld = false,
        wakeBlocked = "The Quick start notification is blocked in Android settings.",
        voice = { OwnVoiceSection() },
        cues = { CuesSwitch(RadioSettings(prefs)) },
    )

    private val touchable: SemanticsMatcher = hasClickAction() or isToggleable() or
        SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    private fun describe(node: SemanticsNode): String {
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() ?: node.config.getOrNull(SemanticsProperties.TestTag) ?: "?"
        return "\"$text\""
    }

    private fun everyTouchTargetIsAtLeast48(fontScale: Float) {
        show(fontScale)
        val density = compose.density.density
        val nodes = compose.onAllNodes(touchable).fetchSemanticsNodes()
        assertTrue("the page has touchable rows at $fontScale×", nodes.size >= 10)
        val small = nodes.filter { n ->
            val b = n.touchBoundsInRoot
            b.height / density < 47.5f || b.width / density < 47.5f
        }.map { n -> "${describe(n)} ${"%.1f".format(n.touchBoundsInRoot.width / density)}×${"%.1f".format(n.touchBoundsInRoot.height / density)} dp" }
        assertTrue("touch targets under 48 dp at $fontScale×: $small", small.isEmpty())
    }

    @Test fun `every touch target on the Feel page is at least 48 dp, at 1x font`() = everyTouchTargetIsAtLeast48(1f)

    @Test fun `every touch target on the Feel page is at least 48 dp, at 1_3x font`() = everyTouchTargetIsAtLeast48(1.3f)

    private fun buttons(key: String) = compose.onAllNodes(hasTestTag("choice:$key:option")).fetchSemanticsNodes()

    private fun choicesAreConnected(fontScale: Float) {
        show(fontScale)
        val density = compose.density.density
        // End of turn and Pause are both shown, so every choice on the page has its group.
        val choices = FeelPage.sections.flatMap { it.switches }.filterIsInstance<FeelChoice<*>>()
        for (choice in choices) {
            val nodes = buttons(choice.key)
            assertEquals("the ${choice.title} group draws one button per option", choice.options.size, nodes.size)
            val sorted = nodes.sortedWith(compareBy({ it.boundsInRoot.top }, { it.boundsInRoot.left }))
            for ((a, b) in sorted.zipWithNext()) {
                // Next to each other in a row, or stacked: the gap between neighbours is a connected group's 2 dp, never a gap of its own.
                val side = b.boundsInRoot.left - a.boundsInRoot.right
                val below = b.boundsInRoot.top - a.boundsInRoot.bottom
                val gap = (if (b.boundsInRoot.top >= a.boundsInRoot.bottom - 1f) below else side) / density
                assertTrue("${choice.title}: neighbours are ${"%.1f".format(gap)} dp apart", gap in -0.5f..4.5f)
            }
        }
    }

    @Test fun `the choices are connected button groups, at 1x font`() = choicesAreConnected(1f)

    @Test fun `the choices are connected button groups, at 1_3x font`() = choicesAreConnected(1.3f)

    private fun sectionsAreSurfaceContainerCards(dark: Boolean) {
        show(1f, dark)
        val scheme = radioColorScheme(dark)
        val cards = compose.onAllNodes(hasTestTag("feel-card")).fetchSemanticsNodes().size
        // Your voice (1), Cues (1), Turns (3 switches, 2 shown with the pause slider: Talking, End of turn, Pause), Starting calls (wake + assistant), Voice (1).
        assertTrue("the page draws its rows as cards, found $cards", cards >= 8)
        val expected = scheme.surfaceContainer.toArgb()
        for (i in 0 until cards) {
            val image = compose.onAllNodes(hasTestTag("feel-card"))[i].captureToImage().asAndroidBitmap()
            // Left edge, mid-height: clear of the corners and of the text.
            val pixel = image.getPixel(6, image.height / 2)
            assertEquals("card $i is surfaceContainer (dark=$dark)", expected, pixel)
        }
    }

    @Test fun `the sections are surfaceContainer cards, light`() = sectionsAreSurfaceContainerCards(false)

    @Test fun `the sections are surfaceContainer cards, dark`() = sectionsAreSurfaceContainerCards(true)
}
