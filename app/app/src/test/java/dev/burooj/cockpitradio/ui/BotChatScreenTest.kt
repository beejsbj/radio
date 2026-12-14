package dev.burooj.cockpitradio.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.burooj.cockpitradio.botchat.BotChatState
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-268, criterion 4: a bot's Bot Chat is its own conversation, and every message says who wrote it: the other
 * bot's name on its messages, this bot's on its own, Burooj's on the right, a Hermes Agent notice as a notice.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34], qualifiers = "w400dp-h1900dp")
class BotChatScreenTest {
    @get:Rule val compose = createComposeRule()

    private val sent = mutableListOf<String>()
    private val retried = mutableListOf<String>()

    private fun show(state: BotChatState = BotChatFixture.state()) {
        compose.setContent {
            RadioTheme {
                BotChatContent(BotChatFixture.otto, state, onSend = { sent += it }, onRetry = { retried += it }, onBack = {})
            }
        }
    }

    @Test fun `each message is labelled with who wrote it, the other bot by name`() {
        show()
        compose.onNodeWithText("Bot Chat").assertExists()
        compose.onNodeWithText("Otto is working…").assertExists()
        // The Librarian's message, delivered into Otto's Bot Chat by message_agent, carries its name (and its face, T-290).
        compose.onNodeWithText("Librarian").assertExists()
        compose.onNodeWithText("The atlas is due Friday.").assertExists()
        // Otto's own messages are plain replies, as in his conversation; Burooj's carry no label either.
        compose.onAllNodesWithText("Otto", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("Ask Librarian when the atlas is due.").assertExists()
        compose.onAllNodesWithText("Burooj").assertCountEquals(0)
        compose.onNodeWithText("Hermes Agent: Background job finished.").assertExists()
    }

    /** T-288, criterion 4: the same back arrow as every other screen, not the word "Back" in a text button. */
    @Test fun `back is the arrow icon named Back, with no text button`() {
        var back = 0
        compose.setContent { RadioTheme { BotChatContent(BotChatFixture.otto, BotChatFixture.state(), onSend = {}, onRetry = {}, onBack = { back++ }) } }
        compose.onAllNodesWithText("Back").assertCountEquals(0)
        val arrow = compose.onNodeWithContentDescription("Back")
        arrow.assertHasClickAction()
        arrow.performClick()
        assertEquals(1, back)
    }

    @Test fun `Burooj's sends show on their way, and one refused for good says why and can be tried again`() {
        show()
        // The conversation's own wording for a send on its way (T-290).
        compose.onNodeWithText("Sending").assertExists()
        compose.onNodeWithText("Not sent: Hermes Agent refused this message (invalid_params).").assertExists()
        // Visible, not squeezed to nothing beside a long reason (the first screenshots showed it so).
        compose.onNodeWithText("Retry").assertIsDisplayed().assertWidthIsAtLeast(40.dp)
        compose.onNodeWithText("Retry").performClick()
        // A Bot Chat send can be tried again but not edited or discarded: nothing behind those buttons yet.
        compose.onAllNodesWithText("Edit").assertCountEquals(0)
        compose.onAllNodesWithText("Discard").assertCountEquals(0)
        // Passed to the busy session's owner: it may have arrived, so it says so and offers no retry.
        compose.onNodeWithText("Passed on while Otto was busy. Radio can't confirm it arrived: check the chat.").assertExists()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        assertEquals(listOf("c_bad"), retried)
    }

    @Test fun `the stream closes when the app goes to the background and reopens when it comes back`() {
        lateinit var registry: androidx.lifecycle.LifecycleRegistry
        val owner = object : androidx.lifecycle.LifecycleOwner { override val lifecycle get() = registry }
        registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(owner)
        registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        val backend = dev.burooj.cockpitradio.botchat.BotChatTestBackend()
        val sends = dev.burooj.cockpitradio.botchat.BotChatSends(
            dev.burooj.cockpitradio.store.AndroidSqlDatabase.open(org.robolectric.RuntimeEnvironment.getApplication(), "bot-chat-lifecycle-test.db"),
            kotlinx.coroutines.Dispatchers.Unconfined,
        )
        val model = dev.burooj.cockpitradio.botchat.BotChatModel("otto", backend, sends, dev.burooj.cockpitradio.botchat.BotChatOutbox(sends, backend))
        backend.events.trySend(dev.burooj.cockpitradio.backend.BotChatEvent.Opened(0, "ep1", false))
        backend.events.trySend(dev.burooj.cockpitradio.backend.BotChatEvent.Working(5, true))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                RadioTheme { BotChatScreen(BotChatFixture.otto, model, onBack = {}) }
            }
        }
        compose.waitForIdle()
        assertEquals(1, backend.openStreams)
        compose.runOnUiThread { registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED }  // Burooj left the app
        compose.waitForIdle()
        assertEquals("no stream, so no history re-reads on bjslab, while the phone is in a pocket", 0, backend.openStreams)
        compose.runOnUiThread { registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(1, backend.openStreams)
        assertEquals(dev.burooj.cockpitradio.backend.StreamCursor("ep1", 5), backend.streamRequests.last())
    }

    @Test fun `the other bot's name is readable in light and dark`() {
        val schemes = mutableListOf<androidx.compose.material3.ColorScheme>()
        compose.setContent {
            RadioTheme(darkTheme = false) { schemes += androidx.compose.material3.MaterialTheme.colorScheme }
            RadioTheme(darkTheme = true) { schemes += androidx.compose.material3.MaterialTheme.colorScheme }
        }
        compose.waitForIdle()
        for (colors in schemes.distinct()) {
            val label = otherBotLabelColor(colors).luminance()
            val back = colors.background.luminance()
            val ratio = (maxOf(label, back) + 0.05) / (minOf(label, back) + 0.05)
            assertTrue("contrast $ratio on ${colors.background}", ratio >= 4.5)
        }
        assertEquals(2, schemes.distinct().size)
    }

    @Test fun `typing and sending hands the text to the Bot Chat`() {
        show()
        compose.onNodeWithTag("composer-field").performTextInput("Ask Librarian about the map.")
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("Ask Librarian about the map."), sent)
    }

    @Test fun `a bot without a Bot Chat says so, with nowhere to type`() {
        show(BotChatState(loading = false, problem = "\"rose\" has no Bot Chat."))
        compose.onNodeWithText("\"rose\" has no Bot Chat.").assertExists()
        compose.onAllNodesWithContentDescription("Send").assertCountEquals(0)
    }
}
