package dev.burooj.cockpitradio.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-289's criteria for the call screen, apart from its pictures (CallScreenScreenshotTest): the face shows the
 * call's presence inside the bot's theme, the transcript follows the end only while Burooj is at the end, and
 * PICK.md's driving-safety rules hold. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class CallScreenTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true)

    private fun line(n: Int) = TranscriptLine(n * 1_000L, if (n % 2 == 1) Speaker.Burooj else Speaker.Bot("otto"), "line %03d of the call".format(n))

    private fun state(phase: CallPhase, lines: List<TranscriptLine> = emptyList(), handsFree: Boolean = true, gateOpen: Boolean = true, mode: CallMode = CallMode.Direct, held: Boolean = false) =
        CallUiState("otto", "Otto", mode = mode, phase = phase, gateOpen = gateOpen, handsFree = handsFree, lines = lines, botNames = mapOf("otto" to "Otto"), held = held)

    private fun presenceShown(state: CallUiState): BotPresence? {
        compose.setContent { RadioTheme { CallContent(state, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        return compose.onNodeWithContentDescription("Otto").fetchSemanticsNode().config.getOrNull(FacePresenceKey)
    }

    // Criterion 2: Speaking, Waiting and Listening map onto BotPresence.
    @Test fun `while Burooj talks the face listens`() = assertEquals(BotPresence.Listening, presenceShown(state(CallPhase.Listening)))

    @Test fun `while the call waits for the bot the face thinks`() = assertEquals(BotPresence.Thinking, presenceShown(state(CallPhase.Waiting)))

    @Test fun `while the bot speaks the face speaks`() = assertEquals(BotPresence.Speaking, presenceShown(state(CallPhase.Speaking)))

    @Test fun `held by a phone call the face goes quiet`() =
        assertEquals(BotPresence.Offline, presenceShown(state(CallPhase.Ready, held = true, gateOpen = false)))

    @Test fun `the screen is drawn in the bot's own theme`() {
        var expected = Color.Unspecified
        compose.setContent {
            RadioTheme {
                expected = MaterialTheme.colorScheme.withAccent(botColor(otto)).primary
                CallContent(state(CallPhase.Ready), otto, onTalk = {}, onEnd = {}, onAllowDownload = {})
            }
        }
        compose.waitForIdle()
        val accent = compose.onNodeWithTag("call").fetchSemanticsNode().config.getOrNull(CallAccentKey)
        assertEquals(expected, accent)
    }

    @Test fun `in live mode Hermes is the large face and the bot is beside him`() {
        compose.setContent { RadioTheme { CallContent(state(CallPhase.Speaking, mode = CallMode.Live), otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        val hermes = compose.onNodeWithContentDescription("Hermes").getUnclippedBoundsInRoot()
        val bot = compose.onNodeWithContentDescription("Otto").getUnclippedBoundsInRoot()
        assertTrue("Hermes's face is the large one", hermes.width > bot.width * 2)
        assertEquals(BotPresence.Speaking, compose.onNodeWithContentDescription("Hermes").fetchSemanticsNode().config.getOrNull(FacePresenceKey))
    }

    @Test fun `in live mode a bot's words are labelled as Hermes relaying it`() {
        val lines = listOf(TranscriptLine(1, Speaker.Hermes, "Asking Otto now."), TranscriptLine(2, Speaker.Bot("otto"), "It came at eleven."))
        compose.setContent { RadioTheme { CallContent(state(CallPhase.Speaking, lines, mode = CallMode.Live), otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Hermes · relaying Otto").assertIsDisplayed()
    }

    // Criterion 3: the transcript follows the end only while Burooj is at the end.
    @Test fun `the transcript stays where Burooj is reading when a new line comes, until he jumps back`() {
        var call by mutableStateOf(state(CallPhase.Listening, (1..40).map(::line)))
        compose.setContent { RadioTheme { CallContent(call, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("line 040 of the call").assertIsDisplayed()

        // A new line while he is at the end: followed.
        call = call.copy(lines = call.lines + line(41))
        compose.waitForIdle()
        compose.onNodeWithText("line 041 of the call").assertIsDisplayed()

        // He scrolls back to read; a new line comes and the list stays where he put it.
        repeat(2) { compose.onNodeWithTag("transcript").performTouchInput { swipeDown() } }
        compose.waitForIdle()
        val reading = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
            .mapNotNull { node -> node.config.getOrNull(SemanticsProperties.Text)?.joinToString()?.takeIf { it.startsWith("line ") } }
            .first()
        val before = compose.onNodeWithText(reading).getUnclippedBoundsInRoot().top
        call = call.copy(lines = call.lines + line(42))
        compose.waitForIdle()
        compose.onNodeWithText("line 042 of the call").assertIsNotDisplayed()
        assertEquals(before, compose.onNodeWithText(reading).getUnclippedBoundsInRoot().top)

        // Jump to latest takes him back, and the list follows again.
        compose.onNodeWithContentDescription("Jump to latest").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("line 042 of the call").assertIsDisplayed()
        call = call.copy(lines = call.lines + line(43))
        compose.waitForIdle()
        compose.onNodeWithText("line 043 of the call").assertIsDisplayed()
    }

    // Criterion 4: PICK.md's driving-safety rules.
    @Test fun `End call is full width and the lowest control`() {
        val calls = listOf(state(CallPhase.Listening, (1..6).map(::line)), state(CallPhase.Speaking, mode = CallMode.Live), state(CallPhase.Ready, held = true, gateOpen = false))
        var shown by mutableStateOf(calls.first())
        compose.setContent { RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        for (call in calls) {
            shown = call
            compose.waitForIdle()
            val root = compose.onRoot().getUnclippedBoundsInRoot()
            val end = compose.onNodeWithText("End call").getUnclippedBoundsInRoot()
            assertTrue("End call spans the screen less its 16 dp margins: ${end.width} of ${root.width}", end.width >= root.width - 32.dp - 1.dp)
            val clickables = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()
            val lowest = clickables.maxBy { it.boundsInRoot.bottom }
            assertEquals("End call is the bottom control", listOf("End call"), lowest.config.getOrNull(SemanticsProperties.Text)?.map { it.text })
        }
    }

    @Test fun `every control's label is an action, and status is never a control`() {
        val actions = Regex("^(Talk|Send|Send now|End call|Jump to latest|Download about \\d+ MB)$")
        val calls = listOf(
            state(CallPhase.Listening, (1..40).map(::line), handsFree = false),
            state(CallPhase.Ready, handsFree = false, gateOpen = false),
            state(CallPhase.Speaking, (1..3).map(::line)),
            state(CallPhase.Speaking, mode = CallMode.Live),
            state(CallPhase.Ready, held = true, gateOpen = false),
            state(CallPhase.NeedsDownloadConsent(330, mobile = true)),
        )
        var shown by mutableStateOf(calls.first())
        compose.setContent { RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        for (call in calls) {
            shown = call
            compose.waitForIdle()
            // Scrolled back, so Jump to latest shows too where there is a long transcript.
            if (call.lines.size > 20) {
                compose.onNodeWithTag("transcript").performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
            for (node in compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()) {
                val label = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                    ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString()
                    ?: (node.children.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() })
                assertTrue("a control labelled \"$label\" in $call", label != null && actions.matches(label))
            }
        }
        // The mode and gate are said, not offered.
        listOf("Direct mode", "Listening").forEach { status ->
            shown = calls[2]
            compose.waitForIdle()
            val node = compose.onNodeWithText(status, substring = true).fetchSemanticsNode()
            assertTrue("$status is not a control", node.config.getOrNull(SemanticsActions.OnClick) == null)
        }
    }
}
