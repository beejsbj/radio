package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.store.BotSummary
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Assert.assertEquals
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
 * The app shell from fixtures (T-269 wave 2, builder C): the bot list with faces, last lines, unread counts
 * and a bot that needs Burooj; the bots' faces in each presence; an empty conversation with the offline
 * pill; and the failed and offline list. Each is saved light and dark under build/screenshots/T-269/wave2-c/,
 * committed under docs/proof/T-269/wave2-c/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class ShellScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val now = ZonedDateTime.of(2026, 12, 14, 16, 30, 0, 0, ZoneOffset.UTC)
    private val bots = listOf(
        Bot("otto", "Otto", "Burooj's default assistant", "#1CC3B0", null, isDefault = true),
        Bot("rose", "Rose", "Home and garden", "#FF5EB1", null, isDefault = false),
        Bot("klaw", "Klaw", "Code and servers", null, null, isDefault = false),
        Bot("cook", "Cook", "Meals and groceries", "orange", null, isDefault = false),
        Bot("coach", "Coach", "Training", "#1084FE", null, isDefault = false),
        Bot("ledger", "Ledger", "Money", "hsl(140 70% 40%)", null, isDefault = false),
    )
    private val summaries = mapOf(
        "otto" to BotSummary("Two meetings today, and the dentist moved to Thursday.", false, "2026-12-14T16:12:00Z", unread = 2),
        "rose" to BotSummary("water the fern by the window", true, "2026-12-14T09:40:00Z"),
        "klaw" to BotSummary("Needs approval: restart the gateway", false, "2026-12-14T15:58:00Z", needsYou = true),
        "cook" to BotSummary("Lentil soup, then the rice for Wednesday.", false, "2026-12-13T19:05:00Z"),
        "coach" to BotSummary("Rest day. A walk counts.", false, "2026-12-10T07:00:00Z"),
    )

    private var opened: String? = null
    private var called: String? = null

    private fun shoot(dark: Boolean, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme(darkTheme = dark) { content() } }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    private val darkState = mutableStateOf(false)

    /** Draws [content] once, then saves it light and dark as [name]-light and [name]-dark, checking each. */
    private fun shootBoth(name: String, check: () -> Unit, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme(darkTheme = darkState.value) { content() } }
        for (dark in listOf(false, true)) {
            darkState.value = dark
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            check()
            save("$name-${if (dark) "dark" else "light"}")
        }
    }

    private fun save(name: String) {
        val dir = File("build/screenshots/T-269/wave2-c").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    @Composable
    private fun home(state: BotsState = BotsState.Loaded(bots)) =
        BotListContent(state, summaries, hasKey = true, onOpen = { opened = it }, onRetry = {}, showSetupHint = true, now = now, onCall = { called = it.id })

    private fun assertHome() {
        compose.onNodeWithText("Klaw needs you").assertIsDisplayed()
        compose.onNodeWithText("Needs you").assertIsDisplayed()
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        compose.onNodeWithText("You: water the fern by the window").assertIsDisplayed()
        // A bot with nothing said yet shows who it is instead of an empty line.
        compose.onNodeWithText("Money").assertIsDisplayed()
        // The thumb-height call button (T-291).
        compose.onNodeWithContentDescription("Call Otto").assertIsDisplayed()
    }

    @Test fun `the bot list, light`() {
        shoot(dark = false) { home() }
        assertHome()
        save("light")
    }

    @Test fun `the bot list, dark`() {
        shoot(dark = true) { home() }
        assertHome()
        save("dark")
    }

    @Test fun `a tap on a bot opens its conversation`() {
        shoot(dark = false) { home() }
        compose.onNodeWithContentDescription("Klaw, needs you").performClick()
        assertEquals("klaw", opened)
    }

    @Test fun `the call button at the bottom calls the default bot`() {
        shoot(dark = false) { home() }
        compose.onNodeWithContentDescription("Call Otto").performClick()
        assertEquals("otto", called)
    }

    @Test fun `the bot list offline says so`() {
        shootBoth("offline", check = {
            // The pill says offline once; the subtitle keeps saying who needs Burooj.
            compose.onNodeWithTag("offline-pill").assertIsDisplayed()
            compose.onAllNodesWithText("Offline · showing saved bots").assertCountEquals(1)
            compose.onNodeWithText("Klaw needs you").assertIsDisplayed()
        }) {
            home(BotsState.Loaded(bots, offline = true))
        }
    }

    @Test fun `a failed list names the problem and offers another try`() {
        shootBoth(
            "failed",
            check = {
                compose.onNodeWithText("Can't reach your bots").assertIsDisplayed()
                compose.onNodeWithText("Try again").assertIsDisplayed()
            },
        ) {
            BotListContent(BotsState.Failed("bjslab didn't answer in 10 s."), emptyMap(), hasKey = true, onOpen = {}, onRetry = {}, now = now)
        }
    }

    @Test fun `an empty conversation greets the bot, and offline floats the pill over it`() {
        shootBoth(
            "empty-offline",
            check = {
                compose.onNodeWithText("Say hello to Rose").assertIsDisplayed()
                compose.onNodeWithTag("offline-pill").assertIsDisplayed()
            },
        ) {
            ConversationContent(
                bot = bots[1],
                messages = emptyList(),
                stream = SyncStatus(connected = false, problem = "No signal"),
                onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
            )
        }
    }

    @Test fun `every bot's face, in every presence`() {
        shootBoth("faces", check = {}) {
            Column(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                bots.forEach { bot ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        BotPresence.entries.forEach { presence -> BotFace(bot, size = 44, presence = presence) }
                    }
                }
                Text(
                    BotPresence.entries.joinToString(" · ") { it.name },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
