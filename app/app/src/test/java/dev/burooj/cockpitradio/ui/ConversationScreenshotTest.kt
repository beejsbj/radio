package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The conversation screen drawn from a fixture, in the light (Studio Lavender) and dark (Night Cockpit)
 * palettes, saved as PNGs for Burooj to compare. T-222 made it; since T-269 slice 1 (the chat in T3 Code's
 * look) the PNGs land in build/screenshots/T-269/slice-1/ and are committed under docs/proof/T-269/slice-1/.
 * T-222's own pictures, in docs/proof/T-222/, are the "before".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17. A tall window, so the
// whole fixture fits in one picture.
@Config(sdk = [34], qualifiers = "w400dp-h1900dp-xhdpi")
class ConversationScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val answers = mutableListOf<Pair<String, String>>()

    private fun show(dark: Boolean) {
        // The tool line's loading shape animates forever; step the clock by hand so the screen settles.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                ConversationContent(
                    bot = ConversationFixture.otto,
                    messages = ConversationFixture.messages,
                    stream = SyncStatus(connected = true, working = true),
                    onSend = {},
                    onAnswer = { card, choice -> answers += card to choice },
                    onRetry = {},
                    onCall = {},
                    onBack = {},
                )
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private fun save(name: String) {
        val dir = File("build/screenshots/T-269/slice-1").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    private fun choice(label: String) = compose.onNode(hasText(label) and isToggleable())

    private fun assertRendered() {
        // The heading, the code and the table cells are their own text, not the reply's raw Markdown.
        compose.onNodeWithText("Deploy checklist").assertExists()
        compose.onNodeWithText("Region").assertExists()
        compose.onNodeWithText("212 ms").assertExists()
        compose.onNodeWithText("kotlin").assertExists()
        compose.onAllNodesWithText("```", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("| ---", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("## ", substring = true).assertCountEquals(0)
        // A question's choices start unanswered. (The reply's table also says "eu-west", so match the toggle.)
        listOf("eu-west", "us-east", "Both at once").forEach { choice(it).assertIsOff() }
        compose.onNodeWithText("Allow Once").assertExists()
        compose.onNodeWithText("“And check the latency in each region.”").assertExists()
    }

    @Test fun `light palette`() {
        show(dark = false)
        assertRendered()
        save("light")
    }

    @Test fun `dark palette`() {
        show(dark = true)
        assertRendered()
        save("dark")
    }

    @Test fun `a tap on an approval card answers that card with the choice tapped`() {
        show(dark = false)
        compose.onNodeWithText("Allow Once").performClick()
        choice("us-east").performClick()
        assertEquals(listOf("a1" to "once", "q1" to "us-east"), answers)
    }
}
