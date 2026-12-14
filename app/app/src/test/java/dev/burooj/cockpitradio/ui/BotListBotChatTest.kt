package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** T-268, criterion 4: the home offers a bot's Bot Chat, on the bots that have one, beside the row's own tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListBotChatTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val bots = listOf(
        Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true, botChat = true),
        Bot("klaw", "Klaw", null, null, null, isDefault = false),
    )
    private val summaries = mapOf("otto" to BotSummary("Two meetings today.", false, "2026-12-14T16:12:00Z", unread = 2))

    @Test fun `a bot with a Bot Chat offers it, and the row still opens the bot's conversation`() {
        var opened: String? = null
        var openedBotChat: String? = null
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = false) {
                BotListContent(
                    BotsState.Loaded(bots), summaries, hasKey = true,
                    onOpen = { opened = it }, onRetry = {}, now = now, onOpenBotChat = { openedBotChat = it },
                )
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()

        // Only Otto has a Bot Chat: one button, its own stop.
        val botChat = compose.onAllNodes(hasClickAction() and hasText("Bot Chat"))
        botChat.assertCountEquals(1)
        botChat[0].performClick()
        assertEquals("otto", openedBotChat)
        assertNull(opened)

        // The row is still one stop that says who it is, and its tap still opens the conversation.
        val otto = compose.onAllNodes(hasClickAction() and hasContentDescription("Otto", substring = true))
        otto.assertCountEquals(1)
        assertEquals("Otto, ready, 2 unread", otto[0].fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString())
        otto[0].performClick()
        assertEquals("otto", opened)
    }

    @Test fun `the Bot Chat button names the bot it opens and has a 48 dp touch target`() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = false) {
                BotListContent(BotsState.Loaded(bots), summaries, hasKey = true, onOpen = {}, onRetry = {}, now = now, onOpenBotChat = {})
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()

        // Several rows may offer one, so a screen reader hears whose it is, not just "Bot Chat".
        val button = compose.onAllNodes(hasClickAction() and hasContentDescription("Bot Chat with Otto"))
        button.assertCountEquals(1)
        // Touch targets count the space around the button too: the semantics bounds use it, the drawn button may be smaller.
        button[0].assertTouchHeightIsEqualTo(48.dp)
    }
}
