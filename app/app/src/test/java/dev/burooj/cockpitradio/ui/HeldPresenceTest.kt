package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Assert.assertEquals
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
}
