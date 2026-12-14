package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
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
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * T-288, criterion 1 (from the evening design review): the home list with bots that have a Bot Chat, a
 * 52-character name and 128 unread, at 1× and 1.3× font, light and dark. A row's name and last line must stay
 * readable: before the fix, the Bot Chat button took about 120 dp of the row and Otto's name collapsed to
 * "…" at 1.3×. Synthetic bots and data only (T-274). The PNGs are saved under build/screenshots/T-288/,
 * committed under docs/proof/T-288/. Since T-291 the list carries the thumb-height "Call Otto" button, as the real home
 * does, so the same rows are checked with it on screen (its pictures are in docs/proof/T-291/after/stress-*).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListStressScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val longName = "The Extremely Thorough Household Paperwork Assistant"
    private val bots = listOf(
        Bot("otto", "Otto", "Default", "#1CC3B0", null, isDefault = true, botChat = true),
        Bot("long", longName, "Forms", "#FF5EB1", null, isDefault = false, botChat = true),
        Bot("klaw", "Klaw", "Code", null, null, isDefault = false, botChat = true),
        Bot("ledger", "Ledger", "Money", "hsl(140 70% 40%)", null, isDefault = false),
    ) + (1..8).map { Bot("b$it", "Bot number $it", "Helper $it", null, null, isDefault = false, botChat = it % 2 == 0) }
    private val ottoLine = "Two meetings today, and the dentist moved to Thursday."
    private val klawLine = "Needs approval: restart the gateway"
    private val summaries = mapOf(
        "otto" to BotSummary(ottoLine, false, "2026-12-14T16:12:00Z", unread = 128),
        "long" to BotSummary("The insurance renewal needs your signature on page four before Friday.", false, "2026-12-14T09:40:00Z", unread = 3),
        "klaw" to BotSummary(klawLine, false, "2026-12-14T15:58:00Z", needsYou = true),
    )

    private val darkState = mutableStateOf(false)

    @Composable
    private fun list() = BotListContent(BotsState.Loaded(bots), summaries, hasKey = true, onOpen = {}, onRetry = {}, now = now, onCall = {})

    /** How many characters of [text] the screen shows: all of it, or up to the ellipsis. */
    private fun shown(text: String): Int {
        val node = compose.onAllNodesWithText(text, useUnmergedTree = true)[0].fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single().getLineEnd(0, visibleEnd = true)
    }

    private fun shootBoth(name: String, fontScale: Float, check: () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                RadioTheme(darkTheme = darkState.value) { list() }
            }
        }
        var failure: AssertionError? = null
        for (dark in listOf(false, true)) {
            darkState.value = dark
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            val dir = File("build/screenshots/T-288").apply { mkdirs() }
            val file = File(dir, "$name-${if (dark) "dark" else "light"}.png")
            file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
            check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
            // Both pictures are saved before a failure is thrown, so a red run still leaves its "before" images.
            try { check() } catch (e: AssertionError) { failure = failure ?: e }
        }
        failure?.let { throw it }
    }

    private fun assertReadable(fontScale: Float) {
        // A short name shows whole, even beside the Default tag, the time and a 128-unread badge.
        assertEquals("Otto, at $fontScale×", "Otto".length, shown("Otto"))
        assertEquals("Klaw, at $fontScale×", "Klaw".length, shown("Klaw"))
        // A 52-character name shows at least its first two words ("The Extremely ...") before it ellipsizes.
        val name = shown(longName)
        assertTrue("the long name shows $name of ${longName.length} characters at $fontScale×", name >= 14)
        // The last lines say something, rather than "Nee…": at least the first two words show (15 characters; main showed "Needs appr…", 11).
        val otto = shown(ottoLine)
        assertTrue("Otto's last line shows $otto characters at $fontScale×", otto >= 15)
        val klaw = shown(klawLine)
        assertTrue("Klaw's last line shows $klaw characters at $fontScale×", klaw >= 15)
        // Bot Chat is still its own button with the bot's name in its TalkBack name.
        listOf("Otto", longName, "Klaw").forEach { compose.onAllNodes(hasClickAction() and hasContentDescription("Bot Chat with $it"))[0].assertExists() }
    }

    @Test fun `the list at 1x keeps each row's name and last line readable beside Bot Chat`() =
        shootBoth("list-1x", 1f) { assertReadable(1f) }

    @Test fun `the list at 1_3x keeps each row's name and last line readable beside Bot Chat`() =
        shootBoth("list-1.3x", 1.3f) { assertReadable(1.3f) }
}
