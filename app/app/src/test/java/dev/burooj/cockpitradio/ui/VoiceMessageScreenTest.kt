package dev.burooj.cockpitradio.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.down
import androidx.compose.ui.test.up
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.RecorderStatus
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.voice.MessageUi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T-224: what Burooj sees and touches on the conversation screen for voice messages. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceMessageScreenTest {
    @get:Rule val compose = createComposeRule()

    private val rose = Bot("rose", "Rose", null, null, null, false)
    private val log = mutableListOf<String>()

    private fun show(messages: List<ChatMessage> = emptyList(), voice: VoiceMessages) {
        compose.setContent {
            RadioTheme {
                WithVoicePlayback(voice) {
                    ConversationContent(
                        bot = rose, messages = messages, stream = SyncStatus(connected = true),
                        onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {}, voice = voice,
                    )
                }
            }
        }
    }

    private fun newAction(body: () -> Unit): () -> Unit = { body() }

    private fun voice(phase: RecorderPhase = RecorderPhase.Idle, text: String = "", notice: String? = null, playing: String? = null) = VoiceMessages(
        available = true,
        ui = MessageUi(RecorderStatus(phase, text)),
        notice = notice,
        playingId = playing,
        press = { log += "press" },
        release = { log += "release" },
        cancel = { log += "cancel" },
        dismissNotice = { log += "dismiss" },
        play = { log += "play ${it.id}" },
    )

    @Test fun `the microphone sits beside the attach button and a tap on it presses and releases`() {
        show(voice = voice())
        compose.onNodeWithTag("mic").assertIsEnabled()
        compose.onNodeWithTag("mic").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("press", "release"), log)
    }

    @Test fun `a screen with no microphone behind it shows no control`() {
        show(voice = VoiceMessages.None)
        compose.onAllNodesWithTag("mic").assertCountEquals(0)
        compose.onAllNodesWithTag("voice-menu").assertCountEquals(0)
    }

    @Test fun `while recording the words so far are shown, with a way to throw it away`() {
        show(voice = voice(RecorderPhase.Recording, "remind me about the dentist"))
        compose.onNodeWithText("“remind me about the dentist”").assertExists()
        compose.onNodeWithTag("cancel-recording").performClick()
        assertEquals(listOf("cancel"), log)
    }

    @Test fun `listening for the phrase says so, naming the bot`() {
        show(voice = voice(RecorderPhase.Armed))
        compose.onNodeWithText("Listening for “Hey Rose, message:”").assertExists()
    }

    @Test fun `a problem is said in words and can be dismissed`() {
        show(voice = voice(notice = "Voice messages need the speech models (about 150 MB). Start a call once on Wi-Fi to get them."))
        compose.onNodeWithText("OK").performClick()
        assertEquals(listOf("dismiss"), log)
    }

    @Test fun `a voice message is marked as spoken, and a typed one is not`() {
        show(
            messages = listOf(
                ChatMessage("c_1", Author.Burooj, "buy oat milk", kind = MessageKind.VoiceMessage),
                ChatMessage("c_2", Author.Burooj, "typed words"),
            ),
            voice = voice(),
        )
        compose.onAllNodesWithText("Voice message").assertCountEquals(1)
        compose.onNodeWithText("buy oat milk").assertExists()
    }

    @Test fun `a voice reply has a play button that plays it, and a typed message's reply has none`() {
        show(
            messages = listOf(
                ChatMessage("r_1", Author.Bot, "Two meetings today.", kind = MessageKind.VoiceReply),
                ChatMessage("r_2", Author.Bot, "Typed answer."),
            ),
            voice = voice(),
        )
        compose.onAllNodesWithTag("play-reply").assertCountEquals(1)
        compose.onNodeWithTag("play-reply").performClick()
        assertEquals(listOf("play r_1"), log)
    }

    @Test fun `a reply being spoken can't be started again`() {
        show(messages = listOf(ChatMessage("r_1", Author.Bot, "Two meetings today.", kind = MessageKind.VoiceReply)), voice = voice(playing = "r_1"))
        compose.onNodeWithTag("play-reply").assertIsNotEnabled()
        compose.onNodeWithText("Speaking…").assertExists()
    }

    @Test fun `holding the mic still sends the release when the screen recomposes under the finger`() {
        // In the app the controls are rebuilt on every recomposition, and pressing the mic recomposes the screen
        // (Idle to Recording). The hold must survive that, or letting go is never heard and the recorder jams.
        var recomposed by mutableStateOf(0)
        compose.setContent {
            RadioTheme {
                recomposed // read, so a change rebuilds the control below with new lambdas
                // New lambda instances each time (built outside the composable, so Compose cannot reuse them),
                // as the app's are whenever one of the values they capture changes.
                val rebuilt = VoiceMessages(
                    available = true,
                    press = newAction { log += "press"; recomposed++ },
                    release = newAction { log += "release" },
                )
                MicControl(rebuilt)
            }
        }
        compose.onNodeWithTag("mic").performTouchInput { down(center) }
        compose.waitForIdle()
        assertEquals("the press recomposed the screen", 1, recomposed)
        compose.onNodeWithTag("mic").performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf("press", "release"), log)
    }
}
