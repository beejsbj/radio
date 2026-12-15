package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-289: the call screen at four moments of a call, light and dark: push-to-talk while Burooj talks, hands-free
 * while the bot speaks, held by a phone call, and live mode while Hermes relays the bot. Synthetic bots and lines
 * only (T-274). Saved under build/screenshots/T-289/, committed under docs/proof/T-289/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class CallScreenScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", "Burooj's default assistant", "#1CC3B0", null, isDefault = true)

    private val lines = listOf(
        TranscriptLine(1_000, Speaker.Burooj, "What's left on today's list?"),
        TranscriptLine(4_000, Speaker.Bot("otto"), "Three things: the garage at four, groceries, and the parcel at the front desk."),
        TranscriptLine(9_000, Speaker.Burooj, "Move groceries to tomorrow morning."),
        TranscriptLine(12_000, Speaker.Bot("otto"), "Done. Groceries are on tomorrow at nine."),
        TranscriptLine(16_000, Speaker.Burooj, "And remind me about the garage at half three."),
    )

    private fun state(
        phase: CallPhase,
        handsFree: Boolean,
        gateOpen: Boolean,
        mode: CallMode = CallMode.Direct,
        held: Boolean = false,
        lines: List<TranscriptLine> = this.lines,
    ) = CallUiState(
        botId = "otto", botName = "Otto", mode = mode, phase = phase, gateOpen = gateOpen, handsFree = handsFree,
        lines = lines, botNames = mapOf("otto" to "Otto"), held = held,
    )

    private fun shoot(name: String, state: CallUiState, check: () -> Unit = {}) {
        val darkState = mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = darkState.value) { CallContent(state, otto, onTalk = {}, onEnd = {}, onAllowDownload = {}) }
        }
        for (dark in listOf(false, true)) {
            darkState.value = dark
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            check()
            val dir = File("build/screenshots/T-289").apply { mkdirs() }
            val file = File(dir, "$name-${if (dark) "dark" else "light"}.png")
            file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
            check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
        }
    }

    @Test fun `push-to-talk, Burooj talking`() =
        shoot("push-to-talk", state(CallPhase.Listening, handsFree = false, gateOpen = true)) {
            compose.onNodeWithText("End call").assertIsDisplayed()
        }

    @Test fun `hands-free, the bot speaking`() =
        shoot(
            "hands-free",
            state(
                CallPhase.Speaking, handsFree = true, gateOpen = true,
                lines = lines + TranscriptLine(18_000, Speaker.Bot("otto"), "I'll remind you at three thirty about the garage."),
            ),
        ) {
            compose.onNodeWithText("End call").assertIsDisplayed()
        }

    @Test fun `held by a phone call`() =
        shoot("held", state(CallPhase.Ready, handsFree = true, gateOpen = false, held = true)) {
            compose.onNodeWithText("End call").assertIsDisplayed()
        }

    @Test fun `live mode, Hermes relaying the bot`() =
        shoot(
            "live",
            state(
                CallPhase.Speaking, handsFree = true, gateOpen = true, mode = CallMode.Live,
                lines = listOf(
                    TranscriptLine(1_000, Speaker.Burooj, "Ask Otto whether the parcel came."),
                    TranscriptLine(2_500, Speaker.Hermes, "Sure, asking Otto now."),
                    TranscriptLine(9_000, Speaker.Bot("otto"), "It came at eleven. It's at the front desk under your name."),
                ),
            ),
        ) {
            compose.onNodeWithText("End call").assertIsDisplayed()
        }
}
