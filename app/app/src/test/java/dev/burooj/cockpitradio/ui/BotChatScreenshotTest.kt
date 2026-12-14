package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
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
 * T-268, criterion 4's picture: Otto's Bot Chat drawn from the plugin's fixture, light and dark, saved under
 * build/screenshots/T-268/ and committed under docs/proof/T-268/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class BotChatScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private fun shoot(dark: Boolean, name: String) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                BotChatContent(BotChatFixture.otto, BotChatFixture.state(), onSend = {}, onRetry = {}, onBack = {})
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("🤖 Librarian").assertExists()
        // What the picture must show: the refused message's Try again, visible beside nothing that squeezes it.
        compose.onNodeWithText("Try again").assertIsDisplayed().assertWidthIsAtLeast(40.dp)
        val dir = File("build/screenshots/T-268").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    @Test fun light() = shoot(dark = false, name = "bot-chat-light")

    @Test fun dark() = shoot(dark = true, name = "bot-chat-dark")
}
