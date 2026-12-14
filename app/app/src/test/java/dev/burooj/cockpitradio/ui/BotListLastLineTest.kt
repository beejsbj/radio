package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** T-288, criterion 8: on the home list a bot's description must not read as something it said. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListLastLineTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val bots = listOf(
        Bot("ledger", "Ledger", "Money", null, null, isDefault = false),
        Bot("cook", "Cook", "Meals and groceries", null, null, isDefault = false),
        Bot("rose", "Rose", null, null, null, isDefault = false),
    )
    private val summaries = mapOf("cook" to BotSummary("Lentil soup, then the rice.", false, "2026-12-13T19:05:00Z"))

    private fun style(text: String): androidx.compose.ui.text.TextStyle {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onAllNodesWithText(text, useUnmergedTree = true)[0].fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single().layoutInput.style
    }

    @Test fun `a bot with nothing said shows its description in italics, and a real line is not italic`() {
        compose.setContent {
            RadioTheme { BotListContent(BotsState.Loaded(bots), summaries, hasKey = true, onOpen = {}, onRetry = {}, now = now) }
        }
        compose.waitForIdle()
        assertEquals("description", FontStyle.Italic, style("Money").fontStyle)
        assertEquals("fallback", FontStyle.Italic, style("No messages yet").fontStyle)
        assertNotEquals("a real last line", FontStyle.Italic, style("Lentil soup, then the rice.").fontStyle)
    }
}
