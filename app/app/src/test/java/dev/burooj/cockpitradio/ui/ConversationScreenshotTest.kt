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
import androidx.compose.runtime.CompositionLocalProvider
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.feed.LocalFeedClock
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.TimeZone
import org.junit.After
import org.junit.Before

/**
 * The conversation screen drawn from a fixture, in the light (Studio Lavender) and dark (Night Cockpit)
 * palettes, saved as PNGs for Burooj to compare. T-222 made it; T-269 slice 1 (the chat in T3 Code's look)
 * committed its pictures under docs/proof/T-269/slice-1/. Since T-269 wave 2 (the feed: work-log folds,
 * receipts, the activity row) they land in build/screenshots/T-269/wave2-a/ and are committed under
 * docs/proof/T-269/wave2-a/; slice 1's pictures are the "before".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17. A tall window, so the
// whole fixture fits in one picture.
@Config(sdk = [34], qualifiers = "w400dp-h2600dp-xhdpi")
class ConversationScreenshotTest {
    @get:Rule val compose = createComposeRule()

    // The steps' times print in the machine's zone: pinned, so the pictures come out the same anywhere.
    private val zone = TimeZone.getDefault()
    @Before fun pinZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    @After fun restoreZone() = TimeZone.setDefault(zone)

    private val answers = mutableListOf<Pair<String, String>>()

    private fun show(dark: Boolean, messages: List<dev.burooj.cockpitradio.conversation.ChatMessage> = ConversationFixture.messages) {
        // The tool line's loading shape animates forever; step the clock by hand so the screen settles.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalFeedClock provides { ConversationFixture.now }) {
                ConversationContent(
                    bot = ConversationFixture.otto,
                    messages = messages,
                    stream = SyncStatus(connected = true, working = true),
                    onSend = {},
                    onAnswer = { card, choice -> answers += card to choice },
                    onRetry = {},
                    onCall = {},
                    onBack = {},
                )
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private fun save(name: String) {
        val dir = File("build/screenshots/T-269/wave2-a").apply { mkdirs() }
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
        // Wave 2: the settled turn's tools are folded and its cards are receipts; the running tools tick.
        compose.onNodeWithText("Worked for 2m 43s").assertExists()
        compose.onNodeWithText("Working for 12s").assertExists()
        compose.onNodeWithText("Allowed once").assertExists()
        compose.onNodeWithText(" · bash -c 'rm -r /home/example/.cache/gradle'").assertExists()
        compose.onNodeWithText("Otto wants to run a command").assertExists()
        compose.onNodeWithText("Allowing lets Otto run this on its server.").assertExists()
        compose.onNodeWithText("Waiting for your answer").assertExists()
        compose.onAllNodesWithText("is reading deploy.log", substring = true).assertCountEquals(0)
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

    /** A bot at work: the activity row with its thinking face and live line, and the work log opened to its steps. */
    private fun working(dark: Boolean) {
        show(dark, ConversationFixture.working)
        compose.onNodeWithText("Otto is running kubectl rollout status deploy/api…").assertExists()
        compose.onNodeWithText("Working for 1m 9s").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Reading the rollout plan").assertExists()
        compose.onNodeWithText("Running kubectl rollout status deploy/api…").assertExists()
        save(if (dark) "working-dark" else "working-light")
    }

    @Test fun `working, light`() = working(dark = false)

    @Test fun `working, dark`() = working(dark = true)

    @Test fun `a tap on an approval card answers that card with the choice tapped`() {
        show(dark = false)
        compose.onNodeWithText("Allow Once").performClick()
        choice("us-east").performClick()
        assertEquals(listOf("a1" to "once", "q1" to "us-east"), answers)
    }
}
