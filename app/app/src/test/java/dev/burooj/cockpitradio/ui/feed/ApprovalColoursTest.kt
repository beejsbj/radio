package dev.burooj.cockpitradio.ui.feed

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.ui.BotTheme
import dev.burooj.cockpitradio.ui.ConversationFixture
import dev.burooj.cockpitradio.ui.RadioTheme
import dev.burooj.cockpitradio.ui.botColor
import dev.burooj.cockpitradio.ui.radioColorScheme
import dev.burooj.cockpitradio.ui.radioExtras
import dev.burooj.cockpitradio.ui.withAccent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * T-288, criterion 7: one meaning per colour (PICK.md). Amber is direct mode and green is "gate open", because the
 * call screen uses them as states, so an approval card's kicker and a receipt's tick use neither.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w384dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApprovalColoursTest {
    @get:Rule val compose = createComposeRule()

    private val open = ChatMessage(
        "a", Author.Bot, "Why it was flagged: recursive delete", kind = MessageKind.Approval,
        card = Card(ConversationFixture.approvalChoices, CardState.Open, null, command = "ls -la /srv/app/cache"),
    )

    private fun kickerColour(dark: Boolean) = run {
        compose.setContent { RadioTheme(darkTheme = dark) { BotTheme(ConversationFixture.otto) { ApprovalCard(ConversationFixture.otto, open) { _, _ -> } } } }
        compose.waitForIdle()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("APPROVAL NEEDED").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        layouts.single().layoutInput.style.color
    }

    @Test fun `an open approval's kicker is the bot's own colour, in light`() {
        val bot = radioColorScheme(false).withAccent(botColor(ConversationFixture.otto)).primary
        val kicker = kickerColour(dark = false)
        assertNotEquals("not direct mode's amber", radioExtras(false).directMode, kicker)
        assertEquals(bot, kicker)
    }

    @Test fun `an open approval's kicker is the bot's own colour, in dark`() {
        val bot = radioColorScheme(true).withAccent(botColor(ConversationFixture.otto)).primary
        val kicker = kickerColour(dark = true)
        assertNotEquals("not direct mode's amber", radioExtras(true).directMode, kicker)
        assertEquals(bot, kicker)
    }

    @Test fun `a receipt's tick is not gate-open green, and a refusal's dash stays quiet`() {
        for (dark in listOf(false, true)) {
            val scheme = radioColorScheme(dark)
            val extras = radioExtras(dark)
            assertNotEquals("tick (dark=$dark)", extras.gateOpen, receiptTickColor(scheme, positive = true))
            assertEquals("tick (dark=$dark)", scheme.onSurfaceVariant, receiptTickColor(scheme, positive = true))
            assertEquals("dash (dark=$dark)", scheme.outline, receiptTickColor(scheme, positive = false))
        }
    }
}
