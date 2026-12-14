package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.feed.ACTIVITY_HOLD_MS
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T-269 wave 2, the feed's behaviour: jump to latest, the pinned send, the activity row's hold and steady streaming. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class FeedScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun show(messages: MutableState<List<ChatMessage>>, working: MutableState<Boolean> = mutableStateOf(false)) {
        compose.setContent {
            RadioTheme {
                ConversationContent(
                    bot = ConversationFixture.otto, messages = messages.value, stream = SyncStatus(connected = true, working = working.value),
                    onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private fun long() = mutableStateOf((1..40).map { ChatMessage("m$it", Author.Bot, "message $it") })

    @Test fun `scrolled up, the jump button shows and takes Burooj back to the latest`() {
        val messages = long()
        show(messages)
        compose.onNodeWithContentDescriptionOrNull("Jump to latest")?.let { error("the jump button shows at the end") }

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("message 40").assertIsDisplayed()
        compose.onNodeWithContentDescriptionOrNull("Jump to latest")?.let { error("the jump button stayed at the end") }
    }

    @Test fun `a message Burooj sends is pinned under the top bar, with room for the reply below`() {
        val messages = long()
        show(messages)
        messages.value = messages.value + ChatMessage("c1", Author.Burooj, "and one more thing")
        compose.waitForIdle()

        val list = compose.onNodeWithTag("messages").getUnclippedBoundsInRoot()
        val mine = compose.onNodeWithText("and one more thing").getUnclippedBoundsInRoot()
        assertTrue("sent message at ${mine.top}, list from ${list.top}", mine.top - list.top < 40.dp)
    }

    @Test fun `the activity row stays a moment after the work ends, then goes`() {
        val running = ChatMessage("k1", Author.Bot, "is running ls…", streaming = true, kind = MessageKind.Tool)
        val messages = mutableStateOf(listOf(ChatMessage("u1", Author.Burooj, "list it"), running))
        val working = mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        show(messages, working)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Otto is running ls…").assertExists()

        messages.value = listOf(messages.value[0], running.copy(streaming = false))
        working.value = false
        compose.mainClock.advanceTimeBy(ACTIVITY_HOLD_MS / 2)
        compose.onNodeWithText("Otto is running ls…").assertExists()
        compose.mainClock.advanceTimeBy(ACTIVITY_HOLD_MS + 300)
        compose.onAllNodesWithText("Otto is running ls…").assertCountEquals(0)
    }

    @Test fun `a link still being written shows as its words, never its Markdown`() {
        show(mutableStateOf(listOf(ChatMessage("r", Author.Bot, "see [the docs](https://exa", streaming = true))))
        compose.onAllNodesWithText("](", substring = true).assertCountEquals(0)
        compose.onNodeWithText("see the docs", substring = true).assertExists()
    }

    // Review of #64, round 2: Burooj approves on what the card shows, so the command as written is always in reach.
    private val why = "Why it was flagged: recursive delete"

    @Test fun `an approval's command shows as written on a tap`() {
        val raw = "bash -c 'rm -r /tmp/cockpit-t222'"
        show(mutableStateOf(listOf(ChatMessage("a", Author.Bot, why, kind = MessageKind.Approval,
            card = Card(ConversationFixture.approvalChoices, command = raw)))))
        compose.onNodeWithText("rm -r /tmp/cockpit-t222").assertExists()
        compose.onNodeWithText("Show as written").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(raw).assertExists()
    }

    @Test fun `a settled approval's receipt names the command as written`() {
        show(mutableStateOf(listOf(ChatMessage("a", Author.Bot, why, kind = MessageKind.Approval,
            card = Card(ConversationFixture.approvalChoices, CardState.Answered, "once", command = "bash -c 'ls /tmp'")))))
        compose.onNodeWithText(" · bash -c 'ls /tmp'").assertExists()
    }

    // Review of #64, round 2: every tap target in the feed is at least 48 dp, whatever it looks like.

    @Test fun `the jump button's target is 48 dp`() {
        show(long())
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Jump to latest").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test fun `a receipt, a work log's header and an answer chip are 48 dp tall`() {
        show(mutableStateOf(listOf(
            ChatMessage("t", Author.Bot, "is reading deploy.log…", kind = MessageKind.Tool, turnId = "t1"),
            ChatMessage("a", Author.Bot, why, kind = MessageKind.Approval, turnId = "t1",
                card = Card(ConversationFixture.approvalChoices, CardState.Answered, "once", command = "ls")),
            ChatMessage("q", Author.Bot, "Which region?", kind = MessageKind.Question, turnId = "t1",
                card = Card(listOf("eu-west", "us-east").map { CardChoice(it, it) })),
        )))
        compose.onNodeWithText("Allowed once").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Worked").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("eu-west").assertHeightIsAtLeast(48.dp)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNodeWithContentDescriptionOrNull(label: String) =
        onAllNodes(androidx.compose.ui.test.hasContentDescription(label)).fetchSemanticsNodes().firstOrNull()
}
