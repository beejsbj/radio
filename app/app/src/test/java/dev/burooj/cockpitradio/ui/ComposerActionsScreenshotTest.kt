package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.RecorderStatus
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.voice.MessageUi
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Builder B's states for T-269 wave 2, in light and dark, as PNGs for Burooj to look at: the composer with words
 * (the filled Send), the composer while dictating (the waveform), the failure states (an unsent message, a failed
 * turn, and a failed turn's Retry), and the sheet a held reply opens. Written to build/screenshots/T-269/wave2-b/<state>/{light,dark}.png and
 * committed under docs/proof/T-269/wave2-b/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class ComposerActionsScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, null, null, true)

    private val conversation = listOf(
        ChatMessage("c1", Author.Burooj, "What's on my calendar this afternoon?"),
        ChatMessage(
            "r1", Author.Bot,
            "Two things:\n\n- **2:30** call with the landlord about the lease\n- **4:00** dentist, 20 minutes away\n\n" +
                "Want me to set a reminder to leave at 3:35?",
        ),
        ChatMessage("c2", Author.Burooj, "Yes, and move the landlord call to tomorrow.", turn = "t2"),
        ChatMessage("turn:t2", Author.Notice, TURN_FAILED, turn = "t2"),
        ChatMessage("c3", Author.Burooj, "Here's the lease scan", delivery = Delivery.Failed, problem = "That file is over 20 MB, which is the most Radio sends."),
    )

    private fun voice(phase: RecorderPhase = RecorderPhase.Idle, words: String = "") =
        VoiceMessages(available = true, ui = MessageUi(RecorderStatus(phase, words)))

    private fun show(dark: Boolean, messages: List<ChatMessage>, voice: VoiceMessages) {
        // The waveform and the recording halo animate forever: step the clock by hand so the screen settles.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                WithVoicePlayback(voice) {
                    ConversationContent(
                        bot = otto, messages = messages, stream = SyncStatus(connected = true),
                        onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {}, voice = voice,
                    )
                }
            }
        }
        settle()
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
    }

    /** Every window on screen, bottom first (the screen, then a sheet over it), drawn into one picture. */
    private fun save(state: String, dark: Boolean) {
        val count = compose.onAllNodes(isRoot()).fetchSemanticsNodes().size
        val roots = (0 until count).map {
            compose.onAllNodes(isRoot())[it].captureToImage().asAndroidBitmap()
        }
        val base = roots.first().copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(base)
        roots.drop(1).forEach { canvas.drawBitmap(it, 0f, (base.height - it.height).toFloat(), null) }
        val dir = File("build/screenshots/T-269/wave2-b/$state").apply { mkdirs() }
        val file = File(dir, "${if (dark) "dark" else "light"}.png")
        file.outputStream().use { base.compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    private fun composing(dark: Boolean) {
        show(dark, conversation, voice())
        compose.onNodeWithTag("composer-field").performTextInput("Try the lease again as a photo")
        settle()
        compose.onNodeWithText("Not sent: That file is over 20 MB, which is the most Radio sends.").assertExists()
        save("composer-and-failures", dark)
    }

    /** The latest turn failed and nothing came after it: its notice offers Retry, which asks c2 again. */
    private fun failedTurn(dark: Boolean) {
        show(dark, conversation.take(4), voice())
        compose.onNodeWithText("Retry").assertExists()
        save("failed-turn-retry", dark)
    }

    private fun dictating(dark: Boolean) {
        show(dark, conversation.take(2), voice(RecorderPhase.Recording, "remind me to leave at three thirty five"))
        compose.onNodeWithTag("dictation-wave").assertExists()
        save("dictating", dark)
    }

    /**
     * Robolectric finds the sheet's own window but draws it blank, so the picture draws the sheet's list in place,
     * over a scrim, in the sheet's container: the same [ActionList] the real sheet shows. The behaviour tests open
     * the real sheet ([ComposerActionsTest]).
     */
    @OptIn(ExperimentalMaterial3Api::class)
    private fun holding(dark: Boolean) {
        val messages = conversation.take(2)
        val voice = voice()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                WithVoicePlayback(voice) {
                    Box(Modifier.fillMaxSize()) {
                        ConversationContent(
                            bot = otto, messages = messages, stream = SyncStatus(connected = true),
                            onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {}, voice = voice,
                        )
                        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
                        Surface(
                            shape = BottomSheetDefaults.ExpandedShape,
                            color = BottomSheetDefaults.ContainerColor,
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                BottomSheetDefaults.DragHandle()
                                ActionList(messages[1], voice, onCopy = {}, onReadAloud = {}, onSelect = {}, onShare = {})
                            }
                        }
                    }
                }
            }
        }
        settle()
        compose.onNodeWithText("Read aloud").assertExists()
        save("actions-sheet", dark)
    }

    private fun emptyComposer(dark: Boolean) {
        show(dark, conversation.take(2) + ChatMessage("v1", Author.Burooj, "and text Sara I'm running late", kind = MessageKind.VoiceMessage), voice(RecorderPhase.Armed))
        save("mic", dark)
    }

    @Test fun `composer and failures, light`() = composing(dark = false)
    @Test fun `composer and failures, dark`() = composing(dark = true)
    @Test fun `failed turn with Retry, light`() = failedTurn(dark = false)
    @Test fun `failed turn with Retry, dark`() = failedTurn(dark = true)
    @Test fun `dictating, light`() = dictating(dark = false)
    @Test fun `dictating, dark`() = dictating(dark = true)
    @Test fun `actions sheet, light`() = holding(dark = false)
    @Test fun `actions sheet, dark`() = holding(dark = true)
    @Test fun `empty composer with the mic, light`() = emptyComposer(dark = false)
    @Test fun `empty composer with the mic, dark`() = emptyComposer(dark = true)
}
