package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.botchat.BotChatLine
import dev.burooj.cockpitradio.botchat.BotChatState
import org.junit.Rule
import org.junit.Test
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.unit.dp
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-268's picture, redrawn for T-290 on the conversation's parts: Otto's Bot Chat from the plugin's fixture (synthetic),
 * light and dark, saved under build/screenshots/T-290/ and committed under docs/proof/T-290/after/ (T-268's own pictures stay as they were).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class BotChatScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** The plugin's fixture plus a Markdown reply from the Librarian, so the picture shows a face, a name and Markdown. */
    private fun state() = BotChatFixture.state().let { base ->
        base.copy(lines = base.lines.take(6) + BotChatLine(
            "bc_md", Sender(Sender.Kind.BOT, "librarian", "Librarian"),
            "Two things on the atlas:\n\n- **Due Friday** at 5:00\n- The *map room* is booked until then",
            "2025-12-13T00:02:30.000Z",
        ) + base.lines.drop(6))
    }

    private fun shoot(dark: Boolean, name: String, shown: BotChatState = state()) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                BotChatContent(BotChatFixture.otto, shown, onSend = {}, onRetry = {}, onBack = {})
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        if (shown.lines.any { it.id == "t3" }) {
            // The turns picture: Otto's line right after the Librarian's is under Otto's own face and name.
            compose.onNodeWithTag("speaker-t3", useUnmergedTree = true).assertExists()
        } else {
            compose.onAllNodesWithText("Librarian", useUnmergedTree = true).assertCountEquals(2) // two replies, each with its face and name
            // What the picture must show: the refused message's Retry, visible beside nothing that squeezes it.
            compose.onNodeWithText("Retry").assertIsDisplayed().assertWidthIsAtLeast(40.dp)
        }
        val dir = File("build/screenshots/T-290").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    @Test fun light() = shoot(dark = false, name = "bot-chat-light")

    @Test fun dark() = shoot(dark = true, name = "bot-chat-dark")

    /** Review B1: bots taking turns, Otto speaking right after another bot and one bot speaking twice. */
    @Test fun `turns light`() = shoot(dark = false, name = "bot-chat-turns-light", shown = BotChatFixture.turns())

    @Test fun `turns dark`() = shoot(dark = true, name = "bot-chat-turns-dark", shown = BotChatFixture.turns())
}
