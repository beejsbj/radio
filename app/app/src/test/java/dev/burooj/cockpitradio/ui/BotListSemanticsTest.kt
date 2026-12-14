package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** What TalkBack and a tap reach on the home (T-269, review of #53). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListSemanticsTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val bots = listOf(
        Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true),
        Bot("klaw", "Klaw", null, null, null, isDefault = false),
    )
    private val summaries = mapOf(
        "otto" to BotSummary("Two meetings today.", false, "2026-12-14T16:12:00Z", unread = 2),
        "klaw" to BotSummary("Needs approval: restart the gateway", false, "2026-12-14T15:58:00Z", needsYou = true),
    )

    private fun home(state: BotsState = BotsState.Loaded(bots), onOpen: (String) -> Unit = {}, onRetry: () -> Unit = {}) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = false) {
                BotListContent(state, summaries, hasKey = true, onOpen = onOpen, onRetry = onRetry, now = now)
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    @Test fun `each row is one tappable node that says who it is, how it is, and what is new`() {
        var opened: String? = null
        home(onOpen = { opened = it })

        val otto = compose.onAllNodes(hasClickAction() and hasContentDescription("Otto", substring = true))
        otto.assertCountEquals(1)
        val said = otto[0].fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString()
        assertEquals("Otto, ready, 2 unread", said)
        val klaw = compose.onAllNodes(hasClickAction() and hasContentDescription("Klaw", substring = true))
        klaw.assertCountEquals(1)
        assertEquals("Klaw, needs you", klaw[0].fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString())

        // Nothing else carries the bot's name for TalkBack to stop on a second time.
        compose.onAllNodesWithContentDescription("Otto", substring = true).assertCountEquals(1)

        otto[0].performClick()
        assertEquals("otto", opened)
    }

    @Test fun `a face on its own says whose it is and how it is`() {
        compose.setContent { RadioTheme(darkTheme = false) { BotFace(bots[0], size = 48) } }
        compose.waitForIdle()

        val face = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
        face.assertCountEquals(1)
        assertEquals("Otto", face[0].fetchSemanticsNode().config[SemanticsProperties.ContentDescription].joinToString())
        assertEquals("Ready", face[0].fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun `the offline pill on the home tries again when tapped`() {
        var retried = 0
        home(state = BotsState.Loaded(bots, offline = true), onRetry = { retried++ })

        compose.onNodeWithTag("offline-pill").performClick()

        assertEquals(1, retried)
    }
}
