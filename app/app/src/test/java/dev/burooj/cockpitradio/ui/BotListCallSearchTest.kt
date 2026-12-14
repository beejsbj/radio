package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.StateRestorationTester
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * T-291, the home screen's thumb-reach call button and its bot search (PICK.md: "search and 'Call Otto' at
 * thumb height at the bottom"; evening review item C). Criterion 1: an extended FAB "Call <default bot>", 48 dp
 * or more, with a TalkBack name, that collapses to its icon on scroll and calls the existing call navigation.
 * Criterion 2: a search field that filters the list by name. The bell (criterion 3) went into the ⋮ menu in
 * T-288 (`BotListMenuTest`). Synthetic bots only (T-274).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListCallSearchTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val names = listOf("Otto", "Rose", "Klaw", "Cook", "Coach", "Ledger", "Hermes", "Ivy", "Juno", "Kestrel", "Mabel", "Nora")

    private fun bots(count: Int, withDefault: Boolean = true) =
        names.take(count).mapIndexed { i, n -> Bot(n.lowercase(), n, "Helper $i", null, null, isDefault = withDefault && i == 0) }

    private val summaries = mapOf("otto" to BotSummary("Two meetings today.", false, "2026-12-14T16:12:00Z", unread = 2))
    private val called = mutableListOf<String>()

    private fun show(state: BotsState, hint: Boolean = false) {
        // Frame by frame, as the screenshot tests do: the button's expand animation only settles on a clock we advance.
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme { home(state, hint) } }
        settle()
    }

    /** Lets the button's and the list's animations finish before anything is measured. */
    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(2_000)
    }

    @Composable
    private fun home(state: BotsState, hint: Boolean) =
        BotListContent(state, summaries, hasKey = true, onOpen = {}, onRetry = {}, showSetupHint = hint, now = now, onCall = { called += it.id })

    private fun loaded(count: Int, withDefault: Boolean = true) = BotsState.Loaded(bots(count, withDefault))
    private val fab get() = compose.onNode(hasClickAction() and hasContentDescription("Call Otto"))
    /** A bot's row: its description starts "<name>, ", which the call button's "Call <name>" doesn't. */
    private fun isRow(name: String) = SemanticsMatcher("is ${name}'s row") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("$name,") } == true
    }
    private fun rowOf(name: String) = compose.onNode(isRow(name))

    // ---- criterion 1: the call button ----

    @Test fun `the call button says who it calls, is at least 48 dp, and has a TalkBack name`() {
        show(loaded(12))
        // The label is in the unmerged tree: the button itself carries the name for TalkBack.
        compose.onNodeWithText("Call Otto", useUnmergedTree = true).assertIsDisplayed()
        fab.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    }

    @Test fun `the call button calls the default bot, not the bot at the top of the list`() {
        // Rose is first in the list; Otto is the default.
        val rose = Bot("rose", "Rose", null, null, null, isDefault = false)
        val otto = Bot("otto", "Otto", null, null, null, isDefault = true)
        show(BotsState.Loaded(listOf(rose, otto)))
        fab.performClick()
        assertEquals(listOf("otto"), called)
    }

    @Test fun `the call button collapses to its icon on scroll, keeps its name and size, and opens again on the way back`() {
        show(loaded(12))
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("bots").performTouchInput { swipeUp() }
        settle()
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(0)
        // Collapsed it is still a button: named for TalkBack, 48 dp or more, and it still calls.
        fab.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        assertEquals(listOf("otto"), called)
        compose.onNodeWithTag("bots").performTouchInput { swipeDown() }
        settle()
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun `no call button without a default bot`() {
        show(loaded(12, withDefault = false))
        compose.onAllNodesWithContentDescription("Call Otto").assertCountEquals(0)
        compose.onAllNodes(hasContentDescription("Call", substring = true) and hasClickAction()).assertCountEquals(0)
    }

    @Test fun `a scrolled list stays where it was when the activity is recreated, on rotation, a theme switch or a font change`() {
        val restorer = StateRestorationTester(compose)
        restorer.setContent { RadioTheme { home(loaded(12), hint = false) } }
        compose.waitForIdle()
        compose.onNodeWithTag("bots").performScrollToIndex(11)
        compose.waitForIdle()
        rowOf("Nora").assertIsDisplayed()
        restorer.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        rowOf("Nora").assertIsDisplayed()
    }

    @Test fun `no call button while the bots are loading`() {
        show(BotsState.Loading)
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `the call button never covers the last bot row`() {
        show(loaded(12))
        compose.onNodeWithTag("bots").performScrollToIndex(11)
        settle()
        val last = rowOf("Nora").getBoundsInRoot()
        val button = fab.getBoundsInRoot()
        assertTrue("the last row ends at ${last.bottom}, the button starts at ${button.top}", last.bottom <= button.top)
    }

    @Test fun `the call button never covers the setup card`() {
        // A short list: the card and the rows all fit, and the button sits below them.
        show(loaded(3), hint = true)
        val card = compose.onNodeWithText("Get replies when Radio is closed").getBoundsInRoot()
        val button = fab.getBoundsInRoot()
        assertTrue("the card ends at ${card.bottom}, the button starts at ${button.top}", card.bottom <= button.top)
    }

    // ---- criterion 2: search ----

    @Test fun `search sits behind an icon from 9 bots, and not before`() {
        show(loaded(8))
        compose.onAllNodesWithContentDescription("Search bots").assertCountEquals(0)
    }

    @Test fun `the search icon is there at 9 bots`() {
        show(loaded(9))
        compose.onNodeWithContentDescription("Search bots").assertIsDisplayed().assertHasClickAction()
    }

    @Test fun `typing filters the list by name, ignoring case, and clearing brings every bot back`() {
        show(loaded(12))
        compose.onNodeWithContentDescription("Search bots").performClick()
        settle()
        compose.onNodeWithTag("bot-search").performTextInput("KL")
        settle()
        rowOf("Klaw").assertIsDisplayed()
        compose.onAllNodes(isRow("Otto")).assertCountEquals(0)
        compose.onAllNodes(isRow("Rose")).assertCountEquals(0)
        // Closing the search clears it.
        compose.onNodeWithContentDescription("Close search").performClick()
        settle()
        rowOf("Otto").assertIsDisplayed()
        rowOf("Rose").assertIsDisplayed()
    }

    @Test fun `a name that matches nothing says so`() {
        show(loaded(12))
        compose.onNodeWithContentDescription("Search bots").performClick()
        settle()
        compose.onNodeWithTag("bot-search").performTextInput("zzz")
        settle()
        compose.onNodeWithText("No bot named “zzz”").assertIsDisplayed()
    }

    @Test fun `while searching the call button steps aside`() {
        show(loaded(12))
        compose.onNodeWithContentDescription("Search bots").performClick()
        settle()
        compose.onAllNodes(hasContentDescription("Call Otto") and hasClickAction()).assertCountEquals(0)
        compose.onNodeWithContentDescription("Close search").performClick()
        settle()
        fab.assertIsDisplayed()
    }
}
