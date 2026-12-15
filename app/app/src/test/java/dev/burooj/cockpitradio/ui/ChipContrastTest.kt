package dev.burooj.cockpitradio.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * T-296 (Opus's review of #26): the Feel page's choice buttons and the call screen's status chips, measured with the
 * WCAG ratio in both palettes. A label must read at AA for text (4.5:1) on its chip, chosen or not, and the chosen
 * button must stand apart from its card at 3:1 (WCAG's non-text contrast), since its fill is what says it is chosen.
 * The unchosen chip against the card is printed, not held to a number: that is a look, Burooj's call (see T-296).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChipContrastTest {
    @get:Rule val compose = createComposeRule()

    private class Measured(val name: String, val text: Float, val chosenText: Float, val chosenOnCard: Float, val chipOnCard: Float, val callChipText: Float, val callChipOnPage: Float)

    @Test fun `chip labels read at WCAG AA in both palettes, and the chosen button stands apart from its card`() {
        val measured = mutableMapOf<String, Measured>()
        compose.setContent {
            for (dark in listOf(false, true)) RadioTheme(darkTheme = dark) {
                val chip = feelChoiceColors()
                val scheme = MaterialTheme.colorScheme
                val card = scheme.surfaceContainer
                val name = if (dark) "dark" else "light"
                measured[name] = Measured(
                    name,
                    text = contrast(chip.contentColor, chip.containerColor),
                    chosenText = contrast(chip.checkedContentColor, chip.checkedContainerColor),
                    chosenOnCard = contrast(chip.checkedContainerColor, card),
                    chipOnCard = contrast(chip.containerColor, card),
                    callChipText = contrast(scheme.onSurface, scheme.surfaceContainerHigh),
                    callChipOnPage = contrast(scheme.surfaceContainerHigh, scheme.surface),
                )
            }
        }
        compose.waitForIdle()
        fun f(x: Float) = String.format(Locale.ROOT, "%.2f", x)
        for (m in measured.values) {
            println("T-296 contrast, ${m.name}: Feel label on unchosen ${f(m.text)}:1, on chosen ${f(m.chosenText)}:1, chosen on card ${f(m.chosenOnCard)}:1, unchosen on card ${f(m.chipOnCard)}:1; call chip label ${f(m.callChipText)}:1, call chip on page ${f(m.callChipOnPage)}:1")
            assertTrue("${m.name}: an unchosen label reads at ${f(m.text)}:1", m.text >= 4.5f)
            assertTrue("${m.name}: a chosen label reads at ${f(m.chosenText)}:1", m.chosenText >= 4.5f)
            assertTrue("${m.name}: the chosen button stands from its card at ${f(m.chosenOnCard)}:1", m.chosenOnCard >= 3f)
            assertTrue("${m.name}: a call chip's label reads at ${f(m.callChipText)}:1", m.callChipText >= 4.5f)
        }
        assertTrue("both palettes measured", measured.size == 2)
    }
}
