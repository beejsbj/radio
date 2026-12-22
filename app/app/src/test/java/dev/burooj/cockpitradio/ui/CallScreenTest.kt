package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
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
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallRuntimeHarness
import dev.burooj.cockpitradio.calling.CallUiState
import dev.burooj.cockpitradio.calling.DirectNotice
import dev.burooj.cockpitradio.ui.face.isFold
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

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
        return compose.onNodeWithTag(FACE_TAG).fetchSemanticsNode().config.getOrNull(FacePresenceKey)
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

    @Test fun `in live mode Radio is the large face beside the bot`() {
        compose.setContent { RadioTheme { CallContent(state(CallPhase.Speaking, mode = CallMode.Live), otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        val radio = compose.onNodeWithTag(FACE_TAG).getUnclippedBoundsInRoot()
        val bot = compose.onNodeWithTag(SMALL_FACE_TAG).getUnclippedBoundsInRoot()
        assertTrue("Radio's face is the large one", radio.width > bot.width * 2)
        assertEquals(BotPresence.Speaking, compose.onNodeWithTag(FACE_TAG).fetchSemanticsNode().config.getOrNull(FacePresenceKey))
    }

    @Test fun `in live mode a bot's words are labelled as Radio relaying it`() {
        val lines = listOf(TranscriptLine(1, Speaker.Radio, "Asking Otto now."), TranscriptLine(2, Speaker.Bot("otto"), "It came at eleven."))
        compose.setContent { RadioTheme { CallContent(state(CallPhase.Speaking, lines, mode = CallMode.Live), otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Radio · relaying Otto").assertIsDisplayed()
        compose.onNodeWithText("Radio is speaking").assertIsDisplayed()
    }

    @Test fun `only a Direct reply still waiting at End is marked not played`() {
        // The same locked call and answer, once held by Talk, once cut short and once played through.
        fun reply(playback: PlaybackState?): TranscriptLine {
            val engine = CallEngine("synthetic")
            val settings = CallSettings(handsFree = false, cues = false)
            engine.handle(CallEvent.CallStarted(0, CallBot("otto", "Otto"), CallMode.Direct, settings, startedLocked = true))
            engine.handle(CallEvent.TalkPressed(100))
            engine.handle(CallEvent.SpeechSegment(500, 200, 400, "What is the forecast?"))
            engine.handle(CallEvent.TalkReleased(600))
            val send = engine.handle(CallEvent.EndOfTurn(700)).filterIsInstance<CallAction.SendVoiceTurn>().single()
            engine.handle(CallEvent.Run(800, RunEvent.TurnStarted("otto", "run", send.clientTurnId)))
            if (playback == null) engine.handle(CallEvent.TalkPressed(900))
            engine.handle(CallEvent.Run(1_000, RunEvent.BotMessage("otto", "run", "answer", "Sunny all day.", true)))
            val ready = engine.handle(CallEvent.Run(1_100, RunEvent.TurnCompleted("otto", "run", send.clientTurnId, "success")))
            if (playback != null) {
                val speech = ready.filterIsInstance<CallAction.Speak>().single()
                engine.handle(CallEvent.Playback(1_200, speech.utteranceId, PlaybackState.Started))
                engine.handle(CallEvent.Playback(2_000, speech.utteranceId, playback))
            }
            val actions = ready + engine.handle(CallEvent.EndRequested(2_100))
            val line = actions.filterIsInstance<CallAction.AppendTranscript>().single().line
            if (playback == null) {
                assertTrue(actions.none { it is CallAction.Speak })
                assertNull(line.turnId)
            }
            return line
        }

        var line by mutableStateOf(reply(PlaybackState.Finished))
        compose.setContent {
            RadioTheme { CallContent(state(CallPhase.Ended, listOf(line), handsFree = false, gateOpen = false),
                otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) }
        }
        compose.onNodeWithText("Otto · Not played").assertDoesNotExist()
        line = reply(PlaybackState.Stopped)
        compose.onNodeWithText("Otto · Not played").assertDoesNotExist()
        line = reply(null)
        compose.onNodeWithText("Otto · Not played").assertIsDisplayed()
        compose.onNodeWithText("Sunny all day.").assertIsDisplayed()
    }

    @Test fun `a configured Live name leaves the Hermes bot distinct`() {
        val bot = otto.copy(id = "hermes", name = "Hermes")
        val lines = listOf(TranscriptLine(1, Speaker.Bot(bot.id), "Synthetic answer."))
        val call = CallUiState(bot.id, bot.name, mode = CallMode.Live, phase = CallPhase.Speaking,
            lines = lines, liveName = "Studio")
        compose.setContent { RadioTheme { CallContent(call, bot, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        compose.onNodeWithText("Studio · relaying Hermes").assertIsDisplayed()
        compose.onNodeWithText("Studio is speaking").assertIsDisplayed()
    }

    // T-457. The HTTP read can outlast both the start window and a second, answered request.
    @Test fun `with cues off a lost answer warns on the original request before the HTTP error`() {
        val call = CallRuntimeHarness()
        val release = CompletableDeferred<Unit>()
        val first = "what is the forecast"
        val second = "what time is it"
        val slow = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                val receipt = call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
                if (transcript != first) return receipt
                release.await()
                throw BackendException.Http(503, "lost response")
            }
        }
        try {
            val runtime = call.start(settings = CallSettings(handsFree = true, cues = false), gateway = slow)
            call.says(first)
            call.waitFor("first POST") { call.backend.voiceTurns.size == 1 }
            val firstId = call.backend.voiceTurns.first().third
            call.says(second)
            call.waitFor("second POST") { call.backend.voiceTurns.size == 2 }
            call.backend.turnStarted("otto", "clock", call.backend.voiceTurns.last().third)
            call.backend.botSays("otto", "reply", "Three.", turnId = "clock")
            call.backend.turnCompleted("otto", "clock")
            // Until the first request has a run of its own, the second answer is held.
            call.justAfterALockTick()
            ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS + 1))
            call.waitFor("the first request times out before the HTTP response") {
                runtime.state.value.directNotices[firstId] == DirectNotice.Unconfirmed
            }
            assertEquals(CallPhase.Waiting, runtime.state.value.phase)
            assertTrue(call.voice.said.isEmpty())

            var shown by mutableStateOf(runtime.state.value)
            compose.setContent { RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
            fun checkOriginal(expected: String = "It may have run. Check before repeating.") {
                compose.waitForIdle()
                assertNull(shown.problem)
                assertEquals(setOf(firstId), shown.directNotices.keys)
                val warning = compose.onNodeWithText(expected).assertIsDisplayed()
                val top = warning.getUnclippedBoundsInRoot().top
                assertTrue(top > compose.onNodeWithText(first).getUnclippedBoundsInRoot().top)
                assertTrue(top < compose.onNodeWithText(second).getUnclippedBoundsInRoot().top)
            }
            checkOriginal()
            // A late start identifies the two jobs. It cannot re-open the expired one.
            call.backend.turnStarted("otto", "forecast", firstId)
            call.saidLine("Three.")
            call.waitFor("the second reply finished") { runtime.state.value.phase == CallPhase.Listening }
            shown = runtime.state.value
            checkOriginal()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(40))
            release.complete(Unit)
            call.waitFor("the late HTTP failure updated the first request") {
                runtime.state.value.directNotices[firstId] == DirectNotice.ReceiptMissing
            }
            shown = runtime.state.value
            checkOriginal("No delivery receipt. Check before repeating the request.")
            assertEquals(listOf(first, second), call.backend.voiceTurns.map { it.second })
            assertEquals(listOf("Three."), call.voice.said.map { it.text })
        } finally {
            release.complete(Unit)
            call.close()
        }
    }

    // T-294 item 2 (evening review item E): waiting and no answer keep the bot's character on the call screen; the
    // state shows as a small badge on it, not as a fold into a planet or a "!" that replaces the face.
    @Test fun `waiting and no answer, the faces keep their character and wear the state as a badge`() {
        var shown by mutableStateOf(state(CallPhase.Waiting))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalPresenceClock provides { compose.mainClock.currentTime }) {
                RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) }
            }
        }
        val cases = listOf(
            Triple(state(CallPhase.Waiting), FACE_TAG, BotPresence.Thinking),
            Triple(state(CallPhase.NoAnswer), FACE_TAG, BotPresence.Failed),
            // Live mode: the bot's small face thinks while a hand-off is out.
            Triple(state(CallPhase.Waiting, mode = CallMode.Live), SMALL_FACE_TAG, BotPresence.Thinking),
        )
        for ((call, tag, presence) in cases) {
            shown = call
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            val face = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config
            assertEquals("$tag in ${call.phase}", presence, face[FacePresenceKey])
            val drawn = face[FaceDrawnKey]
            assertFalse("$tag in ${call.phase} drew \"$drawn\", a fold that hides the character", isFold(drawn))
            compose.onNodeWithTag("$tag badge", useUnmergedTree = true).assertExists()
        }
    }

    // T-294 item 4: TalkBack hears the call's state once. The faces are pictures; the status line, a live region, says it.
    @Test fun `TalkBack hears the bot and its state once, from the status line`() {
        var shown by mutableStateOf(state(CallPhase.Listening))
        compose.setContent { RadioTheme { CallContent(shown, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) } }
        for (call in listOf(state(CallPhase.Listening), state(CallPhase.Waiting, mode = CallMode.Live),
            state(CallPhase.Speaking, mode = CallMode.Live))) {
            shown = call
            compose.waitForIdle()
            for (tag in listOfNotNull(FACE_TAG, SMALL_FACE_TAG.takeIf { call.mode == CallMode.Live })) {
                val face = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config
                assertNull("$tag has no words of its own", face.getOrNull(SemanticsProperties.ContentDescription))
                assertNull("$tag has no state of its own", face.getOrNull(SemanticsProperties.StateDescription))
            }
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription), useUnmergedTree = true).assertCountEquals(0)
            val live = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("one live region", 1, live.size)
            val name = if (call.mode == CallMode.Live) "Radio" else "Otto"
            assertEquals(statusLine(call.phase, "Otto", call.handsFree, voice = name), live.single().config[SemanticsProperties.Text].joinToString())
        }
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

    // T-294 follow-up: turning the phone keeps what Burooj is reading, both as a resize in one composition and when
    // the activity is recreated (its saved state restored into the other layout).
    @Test fun `turning the phone keeps the transcript where Burooj is reading`() {
        val restore = StateRestorationTester(compose)
        var wide by mutableStateOf(true)
        restore.setContent {
            Box(Modifier.size(if (wide) 800.dp else 360.dp, if (wide) 360.dp else 800.dp)) {
                RadioTheme { CallContent(state(CallPhase.Listening, (1..30).map(::line)), otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("transcript").performScrollToIndex(2)
        compose.waitForIdle()
        compose.onNodeWithText("line 003 of the call").assertIsDisplayed()

        wide = false
        compose.waitForIdle()
        compose.onNodeWithText("line 003 of the call").assertIsDisplayed()
        compose.onNodeWithText("line 030 of the call").assertIsNotDisplayed()

        wide = true
        restore.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("line 003 of the call").assertIsDisplayed()
        compose.onNodeWithText("line 030 of the call").assertIsNotDisplayed()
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
