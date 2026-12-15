package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Story 51, scrolling back through a long conversation (T-229): reaching the top of the screen loads
 * the next older page, the message Burooj was looking at stays where it is while older ones arrive
 * above it, and it stops when the conversation's start is reached.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ConversationScrollBackTest {
    @get:Rule val compose = createComposeRule()

    /**
     * 120 messages in each bot's conversation, paged the way the plugin pages them: the newest `limit` older
     * than `before`. [hold] keeps every older page back (not the newest) until it is completed, so a test can
     * look at the screen while the page is on its way. [tall] makes each message several Markdown paragraphs.
     */
    private class LongConversation(private val tall: Boolean = false) : Backend {
        val asked = mutableListOf<Long?>()
        var hold: CompletableDeferred<Unit>? = null

        private fun log(botId: String) = (1..120).map {
            HistoryMessage(
                position = it.toLong(), messageId = "$botId-m$it", fromBurooj = it % 2 == 1, text = text(botId, it), complete = true,
                createdAt = "2026-12-13T08:%02d:%02d.000Z".format(it / 60, it % 60),
            )
        }

        private fun text(botId: String, n: Int) =
            if (!tall) label(botId, n)
            else label(botId, n) + (1..8).joinToString("") { "\n\nParagraph $it of the reply: the quick brown fox jumps over the lazy dog, again and again." } +
                "\n\n" + end(botId, n)

        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true), Bot("rose", "Rose", null, null, null, false))
        override suspend fun sendText(botId: String, text: String, clientMessageId: String) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun history(botId: String, before: Long?, limit: Int): HistoryPage {
            if (botId == "otto") asked += before
            if (before != null) hold?.await()
            val older = log(botId).filter { before == null || it.position < before }
            val page = older.takeLast(limit)
            return HistoryPage(botId, page, if (older.size > page.size) page.first().position else null, "log-1")
        }
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
            emit(ConversationEvent.StreamOpened(0, botId, "epoch-1", false))
            awaitCancellation()
        }
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
    }

    private companion object {
        fun label(botId: String, n: Int) = "$botId message %03d".format(n)
        fun label(n: Int) = label("otto", n)
        /** The last line of a tall message, which is what is on screen when the list is scrolled to its end. */
        fun end(botId: String, n: Int) = "end of $botId %03d".format(n)
    }

    private fun node(text: String) = compose.onNodeWithText(text, substring = true)

    private var shown by mutableStateOf("otto")

    private fun open(backend: LongConversation) {
        val store = ConversationStore(AndroidSqlDatabase.open(RuntimeEnvironment.getApplication(), "scroll-back.db"), Dispatchers.Main.immediate)
        val model = RadioViewModel(backend, store, Outbox(store, backend))
        shown = "otto"
        compose.setContent { RadioTheme { ConversationScreen(model, shown, onCall = {}, onBack = {}) } }
        compose.waitForIdle()
    }

    private fun scrollToTop() {
        compose.onNodeWithTag("messages").performScrollToIndex(0)
        compose.waitForIdle()
    }

    /** Burooj scrolls to the top while the next older page is held back, reads where message 71 is, then lets the page land. */
    private fun theMessageBeingReadStaysPut(tall: Boolean) {
        val backend = LongConversation(tall)
        backend.hold = CompletableDeferred()
        open(backend)
        node(if (tall) end("otto", 120) else label(120)).assertIsDisplayed() // opens at the newest message
        assertEquals("only the newest page was fetched so far", listOf<Long?>(null), backend.asked)

        scrollToTop()
        // The newest page holds messages 71..120, so the first one on screen is 71; the next older page is requested, not here yet.
        assertEquals(listOf<Long?>(null, 71L), backend.asked)
        node("Loading earlier messages…").assertIsDisplayed()
        node(label(70)).assertDoesNotExist()
        val before = node(label(71)).getUnclippedBoundsInRoot().top

        backend.hold!!.complete(Unit)
        compose.waitForIdle()

        // The older page (21..70) has landed above, and message 71 has not moved a pixel.
        node("Loading earlier messages…").assertDoesNotExist()
        node(label(71)).assertIsDisplayed()
        assertEquals(before, node(label(71)).getUnclippedBoundsInRoot().top)

        // And they are there to scroll back to.
        scrollToTop()
        node(label(21)).assertIsDisplayed()
    }

    @Test fun `reaching the top loads the next older page above, and the message being read stays where it was`() =
        theMessageBeingReadStaysPut(tall = false)

    @Test fun `the same with tall Markdown replies`() = theMessageBeingReadStaysPut(tall = true)

    @Test fun `scrolling back through the whole conversation ends at its start and asks for nothing more`() {
        val backend = LongConversation()
        open(backend)

        repeat(5) { scrollToTop() }

        node(label(1)).assertIsDisplayed()
        // Newest page, then 21..70, then 1..20: three requests, and none once the start has been reached.
        assertEquals(listOf<Long?>(null, 71L, 21L), backend.asked)
        scrollToTop()
        assertTrue("it asked again after reaching the start: ${backend.asked}", backend.asked.size == 3)
    }

    @Test fun `a list that has only just opened asks for nothing before it has been placed at its end`() {
        var asked = 0
        val messages = (1..60).map { ChatMessage("m$it", Author.Bot, label(it)) }
        compose.setContent {
            RadioTheme {
                ConversationContent(
                    bot = Bot("otto", "Otto", null, null, null, true), messages = messages, stream = SyncStatus(connected = true),
                    onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
                    hasOlder = true, onLoadOlder = { asked++ },
                )
            }
        }
        compose.waitForIdle()

        // The list starts at its top for a moment before it is scrolled to the newest message: that is not Burooj reaching the top.
        node(label(60)).assertIsDisplayed()
        assertEquals(0, asked)
    }

    @Test fun `confirmed messages arriving ahead of a pending send keep the send in view`() {
        // The store lists a send that has not been confirmed after every confirmed message, so a reply arriving
        // while it waits is inserted ahead of it: the last message does not change, only the count does.
        var messages by mutableStateOf(
            (1..50).map { ChatMessage("m$it", Author.Bot, label(it)) } +
                ChatMessage("pending", Author.Burooj, "the pending send", delivery = Delivery.Sending),
        )
        compose.setContent {
            RadioTheme {
                ConversationContent(
                    bot = Bot("otto", "Otto", null, null, null, true), messages = messages, stream = SyncStatus(connected = true),
                    onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
                )
            }
        }
        compose.waitForIdle()
        node("the pending send").assertIsDisplayed()

        messages = (1..55).map { ChatMessage("m$it", Author.Bot, label(it)) } +
            ChatMessage("pending", Author.Burooj, "the pending send", delivery = Delivery.Sending)
        compose.waitForIdle()

        node("the pending send").assertIsDisplayed()
    }

    @Test fun `switching to another bot while scrolled up opens its conversation at its end`() {
        val backend = LongConversation()
        open(backend)
        node(label(120)).assertIsDisplayed()
        // Burooj drags up through Otto's conversation: he is reading, no longer following the end.
        repeat(3) { compose.onNodeWithTag("messages").performTouchInput { swipeDown() } }
        compose.waitForIdle()
        node(label(120)).assertDoesNotExist()

        shown = "rose"
        compose.waitForIdle()

        node(label("rose", 120)).assertIsDisplayed()
    }
}
