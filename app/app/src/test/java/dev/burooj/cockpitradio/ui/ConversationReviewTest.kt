package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.LinkAnnotation
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.markdown.LocalMarkdownDispatcher
import dev.burooj.cockpitradio.ui.markdown.Markdown
import dev.burooj.cockpitradio.ui.markdown.PARSE_IN_PLACE_LIMIT
import dev.burooj.cockpitradio.ui.markdown.STREAMING_CARET
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the T-222 review asked of the conversation screen: cards, scrolling, links and long replies. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ConversationReviewTest {
    @get:Rule val compose = createComposeRule()

    private val answered = mutableListOf<Pair<String, String>>()
    private val answeredMany = mutableListOf<Pair<String, List<String>>>()

    private fun show(messages: List<ChatMessage>) = show(mutableStateOf(messages))

    private fun show(messages: MutableState<List<ChatMessage>>) {
        compose.setContent {
            RadioTheme {
                ConversationContent(
                    bot = ConversationFixture.otto,
                    messages = messages.value,
                    stream = SyncStatus(connected = true),
                    onSend = {},
                    onAnswer = { card, choice -> answered += card to choice },
                    onRetry = {},
                    onCall = {},
                    onBack = {},
                    onAnswerChoices = { card, choices -> answeredMany += card to choices },
                )
            }
        }
        compose.waitForIdle()
    }

    private fun approval(card: Card = Card(ConversationFixture.approvalChoices, command = "rm -r /tmp/cockpit-t222")) =
        ChatMessage("a1", Author.Bot, ConversationFixture.approvalText, kind = MessageKind.Approval, card = card)

    private fun choice(label: String) = compose.onNode(hasText(label) and isToggleable())

    @Test fun `always allow asks once more before it answers`() {
        show(listOf(approval()))

        compose.onNodeWithText("Always Allow").performClick()
        compose.waitForIdle()
        assertEquals("one tap on Always Allow sends nothing", emptyList<Any>(), answered)

        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<Any>(), answered)

        compose.onNodeWithText("Always Allow").performClick()
        compose.onNodeWithText("Yes, always allow").performClick()
        compose.waitForIdle()
        assertEquals(listOf("a1" to "always"), answered)
    }

    @Test fun `a multi-select question takes several choices and sends them with Send`() {
        val regions = listOf("eu-west", "us-east", "ap-south")
        show(listOf(ChatMessage("q2", Author.Bot, "Which regions?", kind = MessageKind.Question,
            card = Card(regions.map { CardChoice(it, it) }, multiSelect = true))))

        compose.onNodeWithText("Send answers").assertIsNotEnabled()
        choice("ap-south").performClick()
        choice("eu-west").performClick()
        compose.waitForIdle()
        assertEquals("choosing sends nothing yet", emptyList<Any>(), answered + answeredMany)
        choice("eu-west").assertIsOn()
        choice("us-east").assertIsOff()
        choice("ap-south").assertIsOn()

        compose.onNodeWithText("Send answers").performClick()
        compose.waitForIdle()
        // In the order the question offered them.
        assertEquals(listOf("q2" to listOf("eu-west", "ap-south")), answeredMany)
        assertEquals(emptyList<Any>(), answered)
    }

    @Test fun `a refused tap says Radio may not answer it, and that the run is still waiting`() {
        show(listOf(approval(Card(ConversationFixture.approvalChoices, CardState.Refused, "once", "rm -r /tmp/cockpit-t222"))))

        compose.onNodeWithText("Radio isn't allowed to answer this", substring = true).assertExists()
        compose.onNodeWithText("still waiting", substring = true).assertExists()
        compose.onAllNodesWithText("too late", substring = true, ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("expired", substring = true, ignoreCase = true).assertCountEquals(0)
    }

    @Test fun `a streaming reply that ends in a quote shows one caret`() {
        show(listOf(ChatMessage("r", Author.Bot, "> quoting", streaming = true)))

        compose.onAllNodesWithText(STREAMING_CARET, substring = true).assertCountEquals(1)
    }

    private fun longConversation() = mutableStateOf(
        (1..40).map { ChatMessage("m$it", Author.Bot, "message $it") } + ChatMessage("r", Author.Bot, "streaming", streaming = true),
    )

    private fun MutableState<List<ChatMessage>>.grow(text: String) {
        value = value.dropLast(1) + ChatMessage("r", Author.Bot, text, streaming = true)
    }

    @Test fun `a reply that grows doesn't pull Burooj back down once they have scrolled up`() {
        val messages = longConversation()
        show(messages)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNodeWithText("message 1").assertIsDisplayed()

        messages.grow("streaming and growing")
        compose.waitForIdle()

        compose.onNodeWithText("message 1").assertIsDisplayed()
    }

    @Test fun `sending a message while scrolled up goes back to the end`() {
        val messages = longConversation()
        show(messages)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.waitForIdle()

        messages.value = messages.value + ChatMessage("c9", Author.Burooj, "and one more thing")
        compose.waitForIdle()

        compose.onNodeWithText("and one more thing").assertIsDisplayed()
    }

    @Test fun `at the end, a reply that grows stays in view`() {
        val messages = longConversation()
        show(messages)
        compose.onNodeWithText("streaming", substring = true).assertIsDisplayed()

        messages.grow("streaming and growing\n\nand growing more")
        compose.waitForIdle()

        compose.onNodeWithText("and growing more", substring = true).assertIsDisplayed()
    }

    @Test fun `a link can be opened, shows where it goes, and only for web and mail addresses`() {
        show(listOf(ChatMessage("r", Author.Bot,
            "see [the docs](https://example.com/guide), [the old site](HTTP://Old.example.org), " +
                "[write to Otto](mailto:otto@example.com) or [this](javascript:alert)")))

        val text = compose.onNodeWithText("see the docs", substring = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].first()
        val links = text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Url).url }
        assertEquals(listOf("https://example.com/guide", "HTTP://Old.example.org", "mailto:otto@example.com"), links)
        assertTrue(text.text, text.text.contains("the docs (example.com)"))
        assertTrue(text.text, text.text.contains("the old site (Old.example.org)"))
        assertTrue(text.text, text.text.contains("write to Otto (otto@example.com)"))
        assertTrue(text.text, text.text.endsWith("or this"))
    }

    @Test fun `a long reply is parsed off the main thread, its text showing until the blocks are ready`() {
        val scheduler = TestCoroutineScheduler()
        val parsing = StandardTestDispatcher(scheduler)
        val text = "# Long title\n\n" + "word ".repeat(3_000)
        compose.setContent {
            RadioTheme { CompositionLocalProvider(LocalMarkdownDispatcher provides parsing) { Markdown(text) } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("# Long title", substring = true).assertExists()

        scheduler.advanceUntilIdle()
        compose.waitForIdle()

        compose.onNodeWithText("Long title").assertExists()
        compose.onAllNodesWithText("# Long title", substring = true).assertCountEquals(0)
    }

    @Test fun `a reply growing past the in-place limit keeps its blocks while the long parse runs`() {
        val scheduler = TestCoroutineScheduler()
        val parsing = StandardTestDispatcher(scheduler)
        val text = mutableStateOf("# Long title\n\n" + "word ".repeat(700))
        check(text.value.length < PARSE_IN_PLACE_LIMIT)
        compose.setContent {
            RadioTheme { CompositionLocalProvider(LocalMarkdownDispatcher provides parsing) { Markdown(text.value, streaming = true) } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Long title").assertExists()

        // The delta that crosses the limit: the heading stays a heading while the parse runs elsewhere.
        text.value += "word ".repeat(200)
        check(text.value.length > PARSE_IN_PLACE_LIMIT)
        compose.waitForIdle()
        compose.onNodeWithText("Long title").assertExists()
        compose.onAllNodesWithText("# Long title", substring = true).assertCountEquals(0)

        scheduler.advanceUntilIdle()
        compose.waitForIdle()
        compose.onNodeWithText("Long title").assertExists()
        compose.onAllNodesWithText("# Long title", substring = true).assertCountEquals(0)
    }
}
