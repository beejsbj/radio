package dev.burooj.cockpitradio.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Delivery
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.ui.markdown.STREAMING_CARET
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The conversation screen, drawn by Compose under Robolectric, fed the reply captured from Hermes
 * Agent one event at a time: the reply's bubble shows each partial in place before it completes.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ConversationScreenTest {
    @get:Rule val compose = createComposeRule()

    private class SteppedBackend(bots: List<Bot>) : Backend {
        private val botList = bots
        val events = Channel<ConversationEvent>(Channel.UNLIMITED)
        override suspend fun listBots() = botList
        override suspend fun sendText(botId: String, text: String, clientMessageId: String) =
            SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String) =
            SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = events.consumeAsFlow()
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
    }

    @Test fun `a captured reply grows in one bubble on screen, then completes`() {
        val captured = FakeBackend.fromFixtures("captured-otto-count-to-twenty.sse")
        val recorded = runBlocking { captured.events("otto", StreamCursor(null, 0)).toList() }
        val backend = SteppedBackend(runBlocking { captured.listBots() })
        // The store works on the main thread here, so the screen settles before each assertion.
        val store = ConversationStore(AndroidSqlDatabase.open(RuntimeEnvironment.getApplication()), Dispatchers.Main.immediate)
        val model = RadioViewModel(backend, store, Outbox(store, backend))
        compose.setContent { RadioTheme { ConversationScreen(model, "otto", onCall = {}, onBack = {}) } }

        val seen = mutableListOf<String>()
        for (event in recorded) {
            backend.events.trySend(event)
            compose.waitForIdle()
            if (event is ConversationEvent.BotText && !event.complete) {
                val partial = event.text.trimEnd().removeSuffix("▉").trimEnd()
                // The partial, with the streaming caret, in exactly one bubble, which replaced the
                // previous partial rather than adding a bubble beside it.
                compose.onAllNodesWithText("$partial$STREAMING_CARET").assertCountEquals(1)
                seen.lastOrNull()?.takeIf { it != partial }?.let { compose.onAllNodesWithText("$it$STREAMING_CARET").assertCountEquals(0) }
                seen += partial
            }
        }
        check(seen.distinct().size >= 3) { "expected several partials, saw ${seen.distinct().size}" }
        val full = seen.last()
        compose.onNodeWithText(full).assertExists()
        compose.onAllNodesWithText("$full$STREAMING_CARET").assertCountEquals(0)
        // One bubble holds the reply from its first partial to its end.
        compose.onAllNodesWithText("one\ntwo\nthree", substring = true).assertCountEquals(1)
    }

    @Test fun `a message the backend refused for good says why, in plain words, and can be tried again`() {
        val backend = SteppedBackend(listOf(Bot("otto", "Otto", null, null, null, true)))
        val store = ConversationStore(AndroidSqlDatabase.open(RuntimeEnvironment.getApplication(), "screen-refused.db"), Dispatchers.Main.immediate)
        runBlocking {
            store.queueSend("otto", "hello", "c_1")
            store.markNotSent("otto", "c_1", "The backend no longer accepts this phone's key. It may have been revoked: ask for a new one.")
        }
        val model = RadioViewModel(backend, store, Outbox(store, backend))
        compose.setContent { RadioTheme { ConversationScreen(model, "otto", onCall = {}, onBack = {}) } }
        compose.waitForIdle()

        // T-269 wave 2: the reason in words, then Retry as its own button (it was "· tap to try again" on the line).
        // Retry puts it back in the queue; the outbox may deliver it at once, so "no longer refused" is the check.
        compose.onNodeWithText("Not sent: The backend no longer accepts this phone's key. It may have been revoked: ask for a new one.").assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(5_000) { runBlocking { store.conversation("otto").first() }.messages.single().delivery != Delivery.Failed }
    }

    @Test fun `a turn the store records as failed offers Retry, which asks the same question again as a new message`() {
        val backend = SteppedBackend(listOf(Bot("otto", "Otto", null, null, null, true)))
        val store = ConversationStore(AndroidSqlDatabase.open(RuntimeEnvironment.getApplication(), "screen-turn-failed.db"), Dispatchers.Main.immediate)
        runBlocking {
            store.queueSend("otto", "what's the weather?", "c_1")
            store.markSent("otto", "c_1")
            // Stamped by the store's own clock (an empty time), so it sorts after the question, as a live failure does.
            store.apply(ConversationEvent.TurnCompleted(0, "otto", "t1", "failure", ""))
        }
        val model = RadioViewModel(backend, store, Outbox(store, backend))
        compose.setContent { RadioTheme { ConversationScreen(model, "otto", onCall = {}, onBack = {}) } }
        compose.waitForIdle()

        compose.onNodeWithText(TURN_FAILED).assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(5_000) {
            runBlocking { store.conversation("otto").first() }.messages.count { it.author == Author.Burooj && it.text == "what's the weather?" } == 2
        }
        val mine = runBlocking { store.conversation("otto").first() }.messages.filter { it.author == Author.Burooj }
        assertEquals("a new message, not the old one again", 2, mine.map { it.id }.toSet().size)
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }
}
