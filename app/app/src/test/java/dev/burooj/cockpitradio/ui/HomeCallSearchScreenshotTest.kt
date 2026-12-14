package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * T-291: the home screen with a long list of bots, its "Call Otto" button open at the top, collapsed to its
 * icon after a scroll, and with the search open on a few letters. Light and dark. Synthetic bots and data only
 * (T-274). Saved under build/screenshots/T-291/, committed under docs/proof/T-291/after/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class HomeCallSearchScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val bots = listOf(
        Bot("otto", "Otto", "Burooj's default assistant", "#1CC3B0", null, isDefault = true),
        Bot("rose", "Rose", "Home and garden", "#FF5EB1", null, isDefault = false),
        Bot("klaw", "Klaw", "Code and servers", null, null, isDefault = false),
        Bot("cook", "Cook", "Meals and groceries", "orange", null, isDefault = false),
        Bot("coach", "Coach", "Training", "#1084FE", null, isDefault = false),
        Bot("ledger", "Ledger", "Money", "hsl(140 70% 40%)", null, isDefault = false),
        Bot("hermes", "Hermes", "Messenger", null, null, isDefault = false),
        Bot("ivy", "Ivy", "Reading list", null, null, isDefault = false),
        Bot("juno", "Juno", "Travel", null, null, isDefault = false),
        Bot("kestrel", "Kestrel", "Weather", null, null, isDefault = false),
        Bot("mabel", "Mabel", "Calendar", null, null, isDefault = false),
        Bot("nora", "Nora", "Notes", null, null, isDefault = false),
    )
    private val summaries = mapOf(
        "otto" to BotSummary("Two meetings today, and the dentist moved to Thursday.", false, "2026-12-14T16:12:00Z", unread = 2),
        "rose" to BotSummary("water the fern by the window", true, "2026-12-14T09:40:00Z"),
        "klaw" to BotSummary("Needs approval: restart the gateway", false, "2026-12-14T15:58:00Z", needsYou = true),
        "cook" to BotSummary("Lentil soup, then the rice for Wednesday.", false, "2026-12-13T19:05:00Z"),
        "coach" to BotSummary("Rest day. A walk counts.", false, "2026-12-10T07:00:00Z"),
    )

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private fun save(name: String, dark: Boolean) {
        val dir = File("build/screenshots/T-291").apply { mkdirs() }
        val file = File(dir, "$name-${if (dark) "dark" else "light"}.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    private fun shoot(name: String, dark: Boolean, act: () -> Unit = {}, check: () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                BotListContent(BotsState.Loaded(bots), summaries, hasKey = true, onOpen = {}, onRetry = {}, showSetupHint = true, now = now, onCall = {})
            }
        }
        settle()
        act()
        settle()
        check()
        save(name, dark)
    }

    private fun scrollDown() {
        repeat(2) { compose.onNodeWithTag("bots").performTouchInput { swipeUp() } }
    }

    private fun search(text: String) {
        compose.onNodeWithContentDescription("Search bots").performClick()
        settle()
        compose.onNodeWithTag("bot-search").performTextInput(text)
    }

    private fun top(dark: Boolean) = shoot("home-top", dark) {
        compose.onNodeWithContentDescription("Call Otto").assertIsDisplayed()
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(1)
    }

    private fun scrolled(dark: Boolean) = shoot("home-scrolled", dark, act = ::scrollDown) {
        compose.onNodeWithContentDescription("Call Otto").assertIsDisplayed()
        compose.onAllNodesWithText("Call Otto", useUnmergedTree = true).assertCountEquals(0)
    }

    private fun searching(dark: Boolean) = shoot("search-co", dark, act = { search("co") }) {
        compose.onNodeWithContentDescription("Close search").assertIsDisplayed()
        // Cook and Coach; nothing else has "co" in its name.
        compose.onAllNodesWithText("Lentil soup, then the rice for Wednesday.").assertCountEquals(1)
        compose.onAllNodesWithText("Rest day. A walk counts.").assertCountEquals(1)
        compose.onAllNodesWithText("Two meetings today, and the dentist moved to Thursday.").assertCountEquals(0)
    }

    @Test fun `home with a long list, the call button open, light`() = top(false)
    @Test fun `home with a long list, the call button open, dark`() = top(true)
    @Test fun `home scrolled, the call button collapsed to its icon, light`() = scrolled(false)
    @Test fun `home scrolled, the call button collapsed to its icon, dark`() = scrolled(true)
    @Test fun `home searching for co, light`() = searching(false)
    @Test fun `home searching for co, dark`() = searching(true)
}
