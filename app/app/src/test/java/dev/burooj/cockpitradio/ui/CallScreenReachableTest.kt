package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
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
 * PICK.md's driving-safety rule: End call is always full width (of its pane) and reachable. In a landscape car mount
 * (T-294) and in a short portrait window, a split screen or a small phone at the largest text (T-294 follow-up), End
 * call keeps its touch height, on the screen, as the lowest control, and the talk control (or the download's yes) is
 * reachable too, in every moment of a call. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
class CallScreenReachableTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true)

    private fun line(n: Int) = TranscriptLine(n * 1_000L, if (n % 2 == 1) Speaker.Burooj else Speaker.Bot("otto"), "line %03d of the call".format(n))

    private fun state(phase: CallPhase, lines: Int = 6, handsFree: Boolean = true, gateOpen: Boolean = true, mode: CallMode = CallMode.Direct, held: Boolean = false) =
        CallUiState("otto", "Otto", mode = mode, phase = phase, gateOpen = gateOpen, handsFree = handsFree, lines = (1..lines).map(::line), botNames = mapOf("otto" to "Otto"), held = held)

    private val calls = listOf(
        state(CallPhase.Listening, handsFree = false),
        state(CallPhase.Speaking),
        state(CallPhase.Ready, lines = 0, handsFree = false, gateOpen = false),
        state(CallPhase.Waiting, mode = CallMode.Live),
        state(CallPhase.NoAnswer),
        state(CallPhase.Ready, held = true, gateOpen = false),
        state(CallPhase.NeedsDownloadConsent(330, mobile = true), lines = 0),
    ).let { it + it.first().copy(problem = "Not sent: the connection dropped") }

    private fun SemanticsNode.label(): String? =
        config.getOrNull(SemanticsProperties.Text)?.joinToString()
            ?: children.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }

    private fun assertReachable() {
        var shown by mutableStateOf(calls.first())
        compose.setContent { RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        for (call in calls) {
            shown = call
            compose.waitForIdle()
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val dp = compose.density.density
            val minTouch = 48f * dp
            val clickables = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()
            fun on(bounds: Rect) = bounds.top >= root.top - 0.5f && bounds.bottom <= root.bottom + 0.5f && bounds.left >= root.left - 0.5f && bounds.right <= root.right + 0.5f

            val end = clickables.single { it.label() == "End call" }.boundsInRoot
            assertTrue("in ${call.phase}${if (call.held) " held" else ""}: End call is ${end.height / dp} dp tall, wants 48", end.height >= minTouch)
            assertTrue("in ${call.phase}: End call $end is on the screen $root", on(end))
            assertEquals("in ${call.phase}: End call is the lowest control", "End call", clickables.maxBy { it.boundsInRoot.bottom }.label())

            val talkLabels = setOf("Talk", "Send", "Send now", "Download about 330 MB")
            val talk = clickables.single { it.label() in talkLabels }.boundsInRoot
            assertTrue("in ${call.phase}: the talk control is ${talk.height / dp} dp tall, wants 48", talk.height >= minTouch && talk.width >= minTouch)
            assertTrue("in ${call.phase}: the talk control $talk is on the screen $root", on(talk))
            assertTrue("in ${call.phase}: the talk control is above End call, apart from it", talk.bottom <= end.top)
        }
    }

    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
    @Test fun `at 800 by 360 dp, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test fun `at 640 by 360 dp, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi", fontScale = 1.3f)
    @Test fun `at 800 by 360 dp with larger text, End call and the talk control are on the screen and full size`() = assertReachable()

    // T-294 follow-up (Sonnet's review of #28): a short portrait window squeezed End call to 8 dp and 0 dp.
    @Config(sdk = [34], qualifiers = "w360dp-h500dp-port-xhdpi")
    @Test fun `at 360 by 500 dp portrait, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w360dp-h420dp-port-xhdpi")
    @Test fun `at 360 by 420 dp portrait, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-port-xhdpi", fontScale = 2.0f)
    @Test fun `at 360 by 640 dp with the largest text, End call and the talk control are on the screen and full size`() = assertReachable()

    // T-296: the sizes Sonnet probed in its review of #30, at 1.3× text, where compact mode also takes ordinary phones.
    @Config(sdk = [34], qualifiers = "w320dp-h480dp-port-xhdpi", fontScale = 1.3f)
    @Test fun `at 320 by 480 dp with larger text, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w360dp-h360dp-port-xhdpi", fontScale = 1.3f)
    @Test fun `at 360 by 360 dp with larger text, End call and the talk control are on the screen and full size`() = assertReachable()

    @Config(sdk = [34], qualifiers = "w360dp-h300dp-land-xhdpi", fontScale = 1.3f)
    @Test fun `at 360 by 300 dp with larger text, End call and the talk control are on the screen and full size`() = assertReachable()
}
