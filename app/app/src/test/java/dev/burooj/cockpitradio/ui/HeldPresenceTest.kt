package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One held presence for the whole conversation screen (T-269, the #53 reviews): the face, the status line under
 * the name and the empty state's face say the same thing, and a never-synced conversation doesn't greet as new.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class HeldPresenceTest {
    @get:Rule val compose = createComposeRule()

    private val rose = Bot("rose", "Rose", "Home and garden", "#FF5EB1", null, isDefault = false)
    private val asked = ChatMessage("m1", Author.Burooj, "water the plants?")
    private val online = SyncStatus(connected = true)
    private val stream = mutableStateOf(online)
    private val synced = mutableStateOf(true)

    private fun show(messages: List<ChatMessage>) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalPresenceClock provides { compose.mainClock.currentTime }) {
                RadioTheme(darkTheme = false) {
                    ConversationContent(
                        rose, messages, stream.value,
                        onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
                        synced = synced.value,
                    )
                }
            }
        }
        advance(100)
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun face(tag: String) =
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[FacePresenceKey]

    @Test fun `the face and the status line show the same held presence through a flicker`() {
        show(listOf(asked))
        assertEquals(BotPresence.Idle, face("top-bar-face"))

        stream.value = online.copy(working = true)
        advance(400)
        assertEquals(BotPresence.Thinking, face("top-bar-face"))
        compose.onNodeWithText("Thinking…").assertExists()

        // The turn ends a moment later: both keep "Thinking" for the rest of the beat, together.
        stream.value = online
        advance(300)
        assertEquals(BotPresence.Thinking, face("top-bar-face"))
        compose.onNodeWithText("Thinking…").assertExists()
        compose.onAllNodesWithText("Home and garden").assertCountEquals(0)

        advance(2_000)
        assertEquals(BotPresence.Idle, face("top-bar-face"))
        compose.onNodeWithText("Home and garden").assertExists()
    }

    @Test fun `a conversation never synced doesn't greet as new, and one synced and empty does`() {
        synced.value = false
        show(emptyList())
        compose.onAllNodesWithText("Say hello to Rose").assertCountEquals(0)

        synced.value = true
        advance(100)
        compose.onNodeWithText("Say hello to Rose").assertExists()
    }

    @Test fun `the empty state's face follows the presence, grey offline like the header's`() {
        stream.value = SyncStatus(connected = false, problem = "No signal")
        show(emptyList())
        advance(2_000)

        assertEquals(BotPresence.Offline, face("top-bar-face"))
        assertEquals(BotPresence.Offline, face("empty-face"))
    }

    private fun pillShown() = compose.onAllNodesWithTag("offline-pill").fetchSemanticsNodes().isNotEmpty()

    private val dropped = SyncStatus(connected = false, problem = "No signal")

    /** Longer than the pill's slide out (Material's fast spatial spring), shorter than the face's HOLD_MS. */
    private val PILL_EXIT_MS = 600L

    @Test fun `a drop shorter than the hold never shows the offline pill while the face is holding another change`() {
        show(listOf(asked))
        stream.value = online.copy(working = true)
        advance(400)
        assertEquals(BotPresence.Thinking, face("top-bar-face"))

        // The signal drops for 300 ms, well inside the hold the face keeps on what it shows.
        stream.value = dropped
        advance(300)
        assertEquals(BotPresence.Thinking, face("top-bar-face"))
        assertEquals("the pill waits as the face does", false, pillShown())
        stream.value = online.copy(working = true)
        advance(3_000)
        assertEquals(false, pillShown())
    }

    @Test fun `a lasting drop shows the offline pill in the very frame the face goes offline`() {
        show(listOf(asked))
        stream.value = online.copy(working = true)
        advance(400)

        stream.value = dropped
        var frames = 0
        while (face("top-bar-face") != BotPresence.Offline && frames++ < 200) {
            assertEquals("pill and face disagree $frames frames in", false, pillShown())
            advance(16)
        }
        assertEquals(BotPresence.Offline, face("top-bar-face"))
        assertEquals("the face is offline, so the pill is up in the same frame", true, pillShown())
    }

    private val approval = ChatMessage("a1", Author.Bot, "Run ls?", kind = MessageKind.Approval, card = Card(listOf(CardChoice("once", "Allow once"))))

    @Test fun `a lasting drop still shows the offline pill while an approval waits and the face shows Waiting`() {
        show(listOf(asked, approval))
        advance(2_000)
        assertEquals(BotPresence.Waiting, face("top-bar-face"))
        assertEquals("online: no pill", false, pillShown())

        stream.value = dropped
        advance(OFFLINE_ENTRY_MS - 100)
        assertEquals("not yet: it could still be a blip", false, pillShown())
        advance(200)
        assertEquals("Waiting outranks Offline on the face", BotPresence.Waiting, face("top-bar-face"))
        assertEquals("but Burooj must still be told his answer can't reach the bot yet", true, pillShown())
    }

    // T-286 F2: the pill's Waiting case waits out a blip as the face's Offline look does.
    @Test fun `a 300 ms drop while an approval waits never flashes the offline pill`() {
        show(listOf(asked, approval))
        advance(5_000)
        stream.value = dropped
        frames(300) { assertEquals("a blip flashed the pill $it ms in", false, pillShown()) }
        stream.value = online
        frames(3_000) { assertEquals("a blip flashed the pill $it ms after it ended", false, pillShown()) }
        assertEquals(BotPresence.Waiting, face("top-bar-face"))
    }

    // T-286 F3.
    @Test fun `reconnecting while an approval waits takes the offline pill away at once`() {
        show(listOf(asked, approval))
        advance(5_000)
        stream.value = dropped
        advance(3_000)
        assertEquals(true, pillShown())

        stream.value = online
        assertTrue("the pill slides out at once, gone within its exit", pillGoneWithin(PILL_EXIT_MS) )
        assertEquals(BotPresence.Waiting, face("top-bar-face"))
    }

    /** True once the pill's node is gone within [ms] of 16 ms frames: it slides out, so it lingers for its exit. */
    private fun pillGoneWithin(ms: Long): Boolean {
        var at = 0L
        while (pillShown() && at < ms) { advance(16); at += 16 }
        return !pillShown()
    }

    /** Steps [ms] in 16 ms frames, checking [each] with the time into the run. */
    private fun frames(ms: Long, each: (Long) -> Unit) {
        var at = 0L
        while (at < ms) { advance(16); at += 16; each(at) }
    }

    // T-286 criterion 2, the second half: a short blip never shows Offline, on the face or the pill.
    @Test fun `a 300 ms drop after a long quiet shows neither the face's Offline look nor the pill`() {
        show(listOf(asked))
        advance(5_000)
        stream.value = dropped
        frames(300) {
            assertEquals("the face went offline $it ms into a blip", BotPresence.Idle, face("top-bar-face"))
            assertEquals("the pill showed $it ms into a blip", false, pillShown())
        }
        stream.value = online
        frames(3_000) {
            assertEquals("the face went offline $it ms after a blip", BotPresence.Idle, face("top-bar-face"))
            assertEquals("the pill showed $it ms after a blip", false, pillShown())
        }
        compose.onNodeWithText("Home and garden").assertExists()
    }

    @Test fun `a lasting drop after a long quiet shows the face's Offline look and the pill together, at OFFLINE_ENTRY_MS`() {
        show(listOf(asked))
        advance(5_000)
        stream.value = dropped
        var at = 0L
        while (face("top-bar-face") != BotPresence.Offline && at < 5_000) {
            assertEquals("pill and face disagree $at ms in", false, pillShown())
            advance(16); at += 16
        }
        assertEquals(BotPresence.Offline, face("top-bar-face"))
        assertEquals("the face is offline, so the pill is up in the same frame", true, pillShown())
        // The delayed signal flips, then the held presence follows it a frame or two later: both are within this.
        assertTrue("Offline showed $at ms in, not at about $OFFLINE_ENTRY_MS", at in OFFLINE_ENTRY_MS..OFFLINE_ENTRY_MS + 100)
    }

    @Test fun `reconnecting just after the Offline look appears clears the face and the pill at once`() {
        show(listOf(asked))
        advance(5_000)
        stream.value = dropped
        advance(OFFLINE_ENTRY_MS + 100)
        assertEquals(BotPresence.Offline, face("top-bar-face"))
        assertEquals(true, pillShown())

        // 300 ms into the Offline look, well inside the face's usual hold on a change.
        advance(300)
        stream.value = online
        // At once: within the frame or two the held presence takes to follow (the face's hold would keep it 800 ms more).
        advance(48)
        assertEquals("the face leaves Offline at once", BotPresence.Idle, face("top-bar-face"))
        assertTrue("and the pill slides out with it, gone within its exit, not the face's hold", pillGoneWithin(PILL_EXIT_MS))
    }

    @Test fun `an empty conversation while the bot is working shows the activity line and not the empty state`() {
        stream.value = online.copy(working = true)
        show(emptyList())
        advance(500)

        compose.onAllNodesWithText("Say hello to Rose").assertCountEquals(0)
        compose.onNodeWithTag("activity").assertExists()

        // The work ends: the activity line holds a moment as it fades, and only once it has gone is the empty
        // state back (T-286 N3): the two are never on screen together.
        stream.value = online
        frames(1_000) {
            val line = compose.onAllNodesWithTag("activity").fetchSemanticsNodes().isNotEmpty()
            val empty = compose.onAllNodesWithText("Say hello to Rose").fetchSemanticsNodes().isNotEmpty()
            assertFalse("the empty state and the fading activity line both showed $it ms after the work ended", line && empty)
        }
        compose.onNodeWithText("Say hello to Rose").assertExists()
        compose.onAllNodesWithTag("activity").assertCountEquals(0)
    }
}
