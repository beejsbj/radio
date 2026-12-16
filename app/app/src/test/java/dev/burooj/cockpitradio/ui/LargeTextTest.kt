package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallUiState
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.settings.RadioSettings
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * T-296: at large text, words on the call screen and the Feel page either fit, wrap, or end in an ellipsis; a glyph is
 * never cut. An error message is shown whole, and a long bot name never takes the words that say what the call is
 * doing. Synthetic bots and lines only (T-274).
 */
@RunWith(RobolectricTestRunner::class)
// Real text measurement: without it Robolectric lays text out at a nominal width, and nothing looks clipped.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true)
    private val long = Bot("otto", "Bartholomew the Allotment Planner", null, "#1CC3B0", null, isDefault = true)

    private fun line(n: Int) = TranscriptLine(n * 1_000L, if (n % 2 == 1) Speaker.Burooj else Speaker.Bot("otto"), "line %03d of the call".format(n))

    private fun call(phase: CallPhase, bot: Bot = otto, handsFree: Boolean = true, problem: String? = null, held: Boolean = false, mode: CallMode = CallMode.Direct) =
        CallUiState("otto", bot.name, mode = mode, phase = phase, gateOpen = !held, handsFree = handsFree, lines = (1..6).map(::line), botNames = mapOf("otto" to bot.name), problem = problem, held = held)

    private fun show(font: Float, content: @Composable () -> Unit) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, font)) { RadioTheme { content() } }
        }
        compose.waitForIdle()
    }

    /** A text as drawn: its words, whether it ends in an ellipsis, whether a glyph is cut, and whether it took no room. */
    private class Drawn(val text: String, val ellipsized: Boolean, val cut: Boolean, val hidden: Boolean, private val layout: TextLayoutResult, private val how: String) {
        val whole get() = !ellipsized && !cut && !hidden

        /** A line that ends inside a word ("Hands-fr" / "ee"), not after a space or a hyphen. */
        val brokenWord get() = (0 until layout.lineCount - 1).any { line ->
            val end = layout.getLineEnd(line)
            end in 1 until text.length && !text[end - 1].isWhitespace() && text[end - 1] != '-'
        }

        /** Whether [words] are on the screen: on a line before the first that ends in an ellipsis. */
        fun shows(words: String): Boolean {
            if (hidden || cut) return false
            val at = text.indexOf(words).takeIf { it >= 0 } ?: return false
            val line = layout.getLineForOffset(at + words.length - 1)
            val firstCut = (0 until layout.lineCount).firstOrNull { layout.isLineEllipsized(it) } ?: return true
            return line < firstCut
        }

        override fun toString() = "\"$text\" (ellipsized=$ellipsized cut=$cut hidden=$hidden; $how)"
    }

    private fun SemanticsNode.inTranscript(): Boolean {
        var node: SemanticsNode? = this
        while (node != null) {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == "transcript") return true
            node = node.parent
        }
        return false
    }

    /**
     * Every text outside the transcript (whose lines scroll under its fade by design). Cut means the lines laid out
     * are taller than the text's box, or a parent clips the box. A text given no room at all draws nothing, so is not cut.
     */
    private fun drawn(): List<Drawn> = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
        .fetchSemanticsNodes().filterNot { it.inTranscript() }.map { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
            val layout = results.single()
            val text = layout.layoutInput.text.text
            val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
            val hidden = node.size.height == 0
            val overflows = layout.multiParagraph.height > layout.size.height + 1f
            val clipped = node.boundsInRoot.height < node.size.height - 1f || node.boundsInRoot.width < node.size.width - 1f
            val how = "lines ${layout.lineCount} of ${layout.multiParagraph.height} px in a ${layout.size} box, node ${node.size}, shown ${node.boundsInRoot.height} px tall"
            Drawn(text, ellipsized, cut = !hidden && (overflows || clipped), hidden = hidden, layout = layout, how = how)
        }

    private fun assertNothingCut(where: String) {
        val cut = drawn().filter { it.cut }
        assertTrue("$where: cut glyphs in $cut", cut.isEmpty())
    }

    private val moments = listOf(
        call(CallPhase.Listening, handsFree = false, problem = PROBLEM),
        call(CallPhase.Speaking, bot = long),
        call(CallPhase.Waiting, bot = long, mode = CallMode.Live),
        call(CallPhase.NoAnswer, bot = long),
        call(CallPhase.Ready, held = true),
        call(CallPhase.Listening),
    )

    /**
     * Each moment at each size: no glyph cut and, where [roomy], the error shown whole and the status line still showing
     * what the call is doing, however long the bot's name.
     */
    private fun callAtLargeText(font: Float, roomy: Boolean = true) {
        var shown by mutableStateOf(moments.first())
        show(font) { CallContent(shown, if (shown.botName == long.name) long else otto, {}, {}, {}) }
        for (moment in moments) {
            shown = moment
            compose.waitForIdle()
            val where = "${moment.phase}${if (moment.held) " held" else ""} at $font×"
            assertNothingCut(where)
            if (!roomy) continue
            val texts = drawn()
            moment.problem?.let { problem ->
                val shown = texts.single { it.text == problem }
                assertTrue("$where: the error message is shown whole: $shown", shown.whole)
            }
            val doing = when (moment.phase) {
                CallPhase.Speaking -> "speaking"
                CallPhase.Waiting -> "Asking"
                CallPhase.NoAnswer -> "No answer"
                else -> null
            }
            if (doing != null) {
                val status = texts.filter { doing in it.text }
                assertTrue("$where: the status line shows \"$doing\": $status", status.any { it.shows(doing) })
            }
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-port-xhdpi")
    @Test fun `a portrait call at 2x text`() = callAtLargeText(2f)

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test fun `a landscape call at 2x text`() = callAtLargeText(2f)

    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
    @Test fun `a wide landscape call at 1_3x text`() = callAtLargeText(1.3f)

    // The sizes Sonnet probed in its review of #30, at 1.3× text, where compact mode also applies to ordinary phones.
    @Config(sdk = [34], qualifiers = "w320dp-h480dp-port-xhdpi")
    @Test fun `a 320 by 480 window at 1_3x text`() = callAtLargeText(1.3f)

    @Config(sdk = [34], qualifiers = "w360dp-h360dp-port-xhdpi")
    @Test fun `a 360 by 360 window at 1_3x text`() = callAtLargeText(1.3f)

    @Config(sdk = [34], qualifiers = "w360dp-h300dp-land-xhdpi")
    @Test fun `a 360 by 300 window at 1_3x text`() = callAtLargeText(1.3f)

    // A split screen at the largest text: too small for everything, so lines give way whole, never cut.
    @Config(sdk = [34], qualifiers = "w360dp-h360dp-port-xhdpi")
    @Test fun `a 360 by 360 window at 2x text`() = callAtLargeText(2f, roomy = false)

    private fun showFeel(font: Float) {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("t296-feel", Context.MODE_PRIVATE)
        show(font) {
            FeelScreen(
                settings = FeelSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800, wakeListening = WakeListening.WithHeadset),
                onChange = {}, onBack = {}, assistantHeld = false, cues = { CuesSwitch(RadioSettings(prefs)) },
            )
        }
    }

    /** The Feel page's choices on a 360 dp phone: each label whole (the row-or-stack rule), and no glyph cut anywhere. */
    private fun feelAtLargeText(font: Float) {
        showFeel(font)
        assertNothingCut("Feel at $font×")
        val labels = listOf("Hands-free", "Push-to-talk", "Turn model", "Pause", "Kokoro 82M", "Supertonic 3", "With a headset or the car", "Always on", "Off")
        val texts = drawn()
        val missing = labels - texts.map { it.text }.toSet()
        assertTrue("Feel at $font×: missing labels $missing", missing.isEmpty())
        for (shown in texts.filter { it.text in labels }) {
            assertTrue("Feel at $font×: \"${shown.text}\" is shown whole: $shown", shown.whole)
            assertTrue("Feel at $font×: \"${shown.text}\" is not split mid-word: $shown", !shown.brokenWord)
        }
    }

    // Measure the full scrollable page. With gate and admission choices together, the Voice engine
    // section falls below 8000 dp at 2×. Check scrolling separately in a phone-sized window.
    @Config(sdk = [34], qualifiers = "w360dp-h8000dp-xhdpi")
    @Test fun `the Feel page at 360 dp and 1_3x text`() = feelAtLargeText(1.3f)

    @Config(sdk = [34], qualifiers = "w360dp-h10000dp-xhdpi")
    @Test fun `the Feel page at 360 dp and 2x text`() = feelAtLargeText(2f)

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-port-xhdpi")
    @Test fun fastRiskIsInViewBeforeItsEnabledButtonAtDoubleText() {
        showFeel(2f)
        val button = compose.onNodeWithText("Send at once").assertIsEnabled().performScrollTo()
        val words = "Accepted lines can stay in Radio history after take-back"
        val warning = drawn().single { words in it.text }
        assertTrue("The warning is shown whole when Fast first scrolls into view: $warning", warning.whole)
        assertTrue("The warning includes the cutoff", "After a 4 s timeout or End, a late rejection won’t stop it" in warning.text)
        assertTrue("The warning includes completed work", "can’t undo completed actions" in warning.text)
        val bottom = compose.onNodeWithText(words, substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("Read the warning before the button", bottom <= button.fetchSemanticsNode().boundsInRoot.top)
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-port-xhdpi")
    @Test fun `the last Feel choice scrolls fully into view at 2x text`() {
        showFeel(2f)
        compose.onNodeWithText("Supertonic 3").performScrollTo()
        val last = drawn().single { it.text == "Supertonic 3" }
        assertTrue("The final Voice engine label is shown whole after scrolling: $last", last.whole)
    }

    private companion object {
        const val PROBLEM = "Not sent: the connection dropped"
    }
}
