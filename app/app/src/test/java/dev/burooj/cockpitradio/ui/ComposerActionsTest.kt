package dev.burooj.cockpitradio.ui

import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.RecorderStatus
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageAttachment
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.voice.MessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** T-269 wave 2, builder B: the composer's one button and + menu, holding a message for its actions, and failures. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ComposerActionsTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, null, null, true)
    private val log = mutableListOf<String>()
    private val haptics = object : HapticFeedback {
        val done = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { done += hapticFeedbackType }
    }

    private fun voice(phase: RecorderPhase = RecorderPhase.Idle, text: String = "") = VoiceMessages(
        available = true,
        ui = MessageUi(RecorderStatus(phase, text)),
        press = { log += "press" },
        release = { log += "release" },
        cancel = { log += "cancel" },
        play = { log += "play ${it.id}" },
    )

    private fun show(
        messages: List<ChatMessage> = emptyList(),
        voice: VoiceMessages = voice(),
        stream: SyncStatus = SyncStatus(connected = true),
    ) = compose.setContent {
        RadioTheme {
            CompositionLocalProvider(LocalHapticFeedback provides haptics) {
                WithVoicePlayback(voice) {
                    ConversationContent(
                        bot = otto, messages = messages, stream = stream,
                        onSend = { log += "send $it" }, onAnswer = { _, _ -> }, onRetry = { log += "retry $it" },
                        onCall = {}, onBack = {}, voice = voice,
                        onEdit = { log += "edit $it" },
                        onDiscard = { log += "discard $it" },
                        onResend = { text, spoken -> log += "resend $text voice=$spoken" },
                    )
                }
            }
        }
    }

    // The one button ------------------------------------------------------------------------------------

    @Test fun `the button is the mic for an empty field, Send once there are words, and stop while recording`() {
        assertEquals(ComposerAction.Mic, composerAction(voiceAvailable = true, dictating = false, canSend = false))
        assertEquals(ComposerAction.Send, composerAction(voiceAvailable = true, dictating = false, canSend = true))
        assertEquals(ComposerAction.StopRecording, composerAction(voiceAvailable = true, dictating = true, canSend = true))
        assertEquals(ComposerAction.SendDisabled, composerAction(voiceAvailable = false, dictating = false, canSend = false))
    }

    @Test fun `typing turns the mic into Send, and sending empties the field with a light haptic`() {
        show()
        compose.onAllNodesWithContentDescription("Send").assertCountEquals(0)
        compose.onNodeWithTag("mic").assertExists()

        compose.onNodeWithTag("composer-field").performTextInput("hello Otto")
        compose.waitForIdle()
        compose.onAllNodesWithTag("mic").assertCountEquals(0)
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(listOf("send hello Otto"), log)
        assertEquals(listOf(HapticFeedbackType.ContextClick), haptics.done)
        compose.onNodeWithTag("mic").assertExists()
    }

    @Test fun `Send is a full 48 dp touch target, though the round button drawn is 40`() {
        show()
        compose.onNodeWithTag("composer-field").performTextInput("hello")
        compose.waitForIdle()
        // Compose widens the 40 dp button's touch area to the 48 dp minimum, and the 48 dp slot it sits in leaves
        // that room free.
        compose.onNodeWithContentDescription("Send").assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
    }

    @Test fun `the plus offers a voice message beside photo, camera and file, and it starts recording`() {
        show()
        compose.onNodeWithContentDescription("Attach").performClick()
        listOf("Photo", "Camera", "File").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Voice message").performClick()
        assertEquals(listOf("press", "release"), log)
    }

    @Test fun `while recording the field becomes the waveform and the words, and the plus throws it away`() {
        show(voice = voice(RecorderPhase.Recording, "call the plumber"))
        compose.onNodeWithTag("dictation-wave").assertExists()
        compose.onNodeWithText("“call the plumber”").assertExists()
        compose.onAllNodesWithTag("composer-field").assertCountEquals(0)
        compose.onNodeWithContentDescription("Stop and send the voice message").assertExists()
        compose.onNodeWithContentDescription("Cancel and throw it away").performClick()
        assertEquals(listOf("cancel"), log)
    }

    // Holding a message ---------------------------------------------------------------------------------

    private val reply = ChatMessage("r1", Author.Bot, "Two meetings today: **standup** at 10.")

    @Test fun `holding a reply opens its actions, and Copy puts it on the clipboard with a light haptic`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "what's on?"), reply))
        compose.onNodeWithTag("hold-r1").performTouchInput { longClick() }
        compose.waitForIdle()
        assertTrue("a long-press haptic opens it", HapticFeedbackType.LongPress in haptics.done)
        listOf("Copy", "Read aloud", "Select text", "Share").forEach { compose.onNodeWithText(it).assertExists() }

        compose.onNodeWithText("Copy").performClick()
        compose.waitForIdle()

        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        assertEquals(reply.text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(HapticFeedbackType.ContextClick, haptics.done.last())
        compose.onAllNodesWithText("Select text").assertCountEquals(0)
    }

    @Test fun `Read aloud speaks a reply in the bot's voice`() {
        show(listOf(reply))
        compose.onNodeWithTag("hold-r1").performTouchInput { longClick() }
        compose.onNodeWithText("Read aloud").performClick()
        compose.waitForIdle()
        assertEquals(listOf("play r1"), log)
    }

    @Test fun `Burooj's own message can be copied and shared but isn't read aloud`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "buy oat milk")))
        compose.onNodeWithTag("hold-c1").performTouchInput { longClick() }
        compose.onNodeWithText("Copy").assertExists()
        compose.onAllNodesWithText("Read aloud").assertCountEquals(0)
    }

    @Test fun `Select text shows the whole message as selectable text`() {
        show(listOf(reply))
        compose.onNodeWithTag("hold-r1").performTouchInput { longClick() }
        compose.onNodeWithText("Select text").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("select-text").assertExists()
        // T-288, criterion 5: a bot's reply is selected as it reads, not as Markdown source.
        compose.onNode(hasAnyAncestor(hasTestTag("select-text")) and hasText("standup", substring = true)).assertExists()
        compose.onAllNodes(hasAnyAncestor(hasTestTag("select-text")) and hasText("**", substring = true)).assertCountEquals(0)
    }

    @Test fun `Select text opens on a reply with a table and a code block, and shows their words`() {
        val rich = ChatMessage("r2", Author.Bot, "| Day | Plan |\n| --- | --- |\n| Mon | **Gym** |\n\n```\nls -la\n```")
        show(listOf(rich))
        compose.onNodeWithTag("hold-r2").performTouchInput { longClick() }
        compose.onNodeWithText("Select text").performClick()
        compose.waitForIdle()
        compose.onNode(hasAnyAncestor(hasTestTag("select-text")) and hasText("Gym", substring = true), useUnmergedTree = true).assertExists()
        compose.onNode(hasAnyAncestor(hasTestTag("select-text")) and hasText("ls -la", substring = true), useUnmergedTree = true).assertExists()
        compose.onAllNodes(hasAnyAncestor(hasTestTag("select-text")) and hasText("**", substring = true), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `Select text on Burooj's own message keeps his words as he typed them`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "use **bold** please")))
        compose.onNodeWithTag("hold-c1").performTouchInput { longClick() }
        compose.onNodeWithText("Select text").performClick()
        compose.waitForIdle()
        compose.onNode(hasAnyAncestor(hasTestTag("select-text")) and hasText("use **bold** please")).assertExists()
    }

    /** T-288, criterion 5: the sheet's two-line preview drops list markers and heading marks, as it drops bold marks. */
    @Test fun `the action sheet's preview drops list markers and headings`() {
        assertEquals("Two things: 2:30 call 4:00 dentist", preview("Two things:\n- 2:30 call\n- 4:00 dentist"))
        assertEquals("Plan Do this 1st thing then that", preview("## Plan\n* Do this\n1. 1st thing\n+ then that"))
        assertEquals("Two meetings today: standup at 10.", preview(reply.text))
        // A dash inside a line, and a number with no list after it, are words.
        assertEquals("a - b, 3.5 hours", preview("a - b, 3.5 hours"))
    }

    @Test fun `Share hands the text to Android's share sheet`() {
        show(listOf(reply))
        compose.onNodeWithTag("hold-r1").performTouchInput { longClick() }
        compose.onNodeWithText("Share").performClick()
        compose.waitForIdle()

        val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        @Suppress("DEPRECATION") val inner = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, inner.action)
        assertEquals(reply.text, inner.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun `tools, cards and notices have no hold`() {
        show(listOf(
            ChatMessage("t1", Author.Bot, "is running kubectl", kind = MessageKind.Tool),
            ChatMessage("turn:9", Author.Notice, "The turn was cancelled."),
        ))
        compose.onAllNodesWithTag("hold-t1").assertCountEquals(0)
        compose.onAllNodesWithTag("hold-turn:9").assertCountEquals(0)
    }

    // Failures ------------------------------------------------------------------------------------------

    @Test fun `an unsent message says why, and offers Retry, Edit and Discard`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "hello", delivery = Delivery.Failed, problem = "The file is too large.")))
        compose.onNodeWithText("Not sent: The file is too large.").assertExists()
        compose.onNodeWithText("Discard").assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(listOf("retry c1"), log)
    }

    @Test fun `Edit takes a refused message's words back to the composer, and lets the refused message go`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "hello", delivery = Delivery.Failed, problem = "No.")))
        compose.onNodeWithText("Edit").performClick()
        assertEquals(listOf("edit hello", "discard c1"), log)
    }

    @Test fun `Edit on a refused message with files only refills the composer, so the files aren't lost`() {
        val withFile = ChatMessage(
            "c1", Author.Burooj, "the report", delivery = Delivery.Failed, problem = "No.",
            attachments = listOf(MessageAttachment("report.pdf", "application/pdf", 1)),
        )
        show(listOf(withFile))
        compose.onNodeWithText("Edit").performClick()
        assertEquals(listOf("edit the report"), log)
    }

    /** T-288, criterion 9: Retry was error-red, the loudest action, even for a refusal that fails the same way again. */
    @Test fun `Retry is drawn in the same quiet colour as Edit and Discard`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "hello", delivery = Delivery.Failed, problem = "That file is over 20 MB.")))
        fun colour(label: String): androidx.compose.ui.graphics.Color {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(label).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(layouts)
            return layouts.single().layoutInput.style.color
        }
        assertEquals("Retry like Edit", colour("Edit"), colour("Retry"))
        assertEquals("Discard like Edit", colour("Edit"), colour("Discard"))
        // The reason above them is the one thing in red.
        assertTrue("the reason keeps the error colour", colour("Retry") != colourOfReason())
    }

    private fun colourOfReason(): androidx.compose.ui.graphics.Color {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Not sent: That file is over 20 MB.").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single().layoutInput.style.color
    }

    @Test fun `a message still on its way offers no Retry, because the outbox repeats it under the same id`() {
        show(listOf(ChatMessage("c1", Author.Burooj, "hello", delivery = Delivery.Sending)))
        compose.onNodeWithText("Sending").assertExists()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }

    private val asked = ChatMessage("c1", Author.Burooj, "what's the weather?")
    private val failed = ChatMessage("turn:t1", Author.Notice, TURN_FAILED)

    @Test fun `a failed turn is a red notice whose Retry asks the same question again, once`() {
        show(listOf(asked, failed))
        compose.onNodeWithText(TURN_FAILED).assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Retry").performClick() // a second tap sends nothing more
        assertEquals(listOf("resend what's the weather? voice=false"), log)
    }

    @Test fun `a failed voice message is asked again as a voice message`() {
        assertEquals(
            TurnRetry("turn:t1", "what's the weather?", voiceMessage = true),
            turnRetry(listOf(asked.copy(kind = MessageKind.VoiceMessage), failed), working = false),
        )
    }

    @Test fun `Retry is held back when asking again wouldn't be the same question, or the bot is busy`() {
        assertEquals(TurnRetry("turn:t1", asked.text, false), turnRetry(listOf(asked, failed), working = false))
        assertNull("the bot is working", turnRetry(listOf(asked, failed), working = true))
        assertNull("something was said since", turnRetry(listOf(asked, failed, ChatMessage("c2", Author.Burooj, "never mind")), false))
        assertNull("the bot spoke since", turnRetry(listOf(asked, failed, ChatMessage("r2", Author.Bot, "sorry")), false))
        assertNull("the question isn't confirmed delivered", turnRetry(listOf(asked.copy(delivery = Delivery.Sending), failed), false))
        assertNull(
            "its files are gone from the phone",
            turnRetry(listOf(asked.copy(attachments = listOf(MessageAttachment("a.pdf", "application/pdf", 1, remoteId = "f1"))), failed), false),
        )
        assertNull("a call turn isn't re-sent from the chat", turnRetry(listOf(asked.copy(kind = MessageKind.VoiceTurn), failed), false))
        assertNull("a cancelled turn was stopped on purpose", turnRetry(listOf(asked, ChatMessage("turn:t1", Author.Notice, "The turn was cancelled.")), false))
        val cutOff = ChatMessage("restart:e2", Author.Notice, "The backend restarted, so this reply was cut off.")
        assertEquals("a restart cut the reply off", TurnRetry("restart:e2", asked.text, false), turnRetry(listOf(asked, cutOff), false))
    }

    @Test fun `with two questions sent, Retry asks again the one whose turn failed, not the latest`() {
        val first = ChatMessage("c1", Author.Burooj, "first", turn = "t1")
        val second = ChatMessage("c2", Author.Burooj, "second")
        val firstFailed = ChatMessage("turn:t1", Author.Notice, TURN_FAILED, turn = "t1")
        assertEquals(TurnRetry("turn:t1", "first", false), turnRetry(listOf(first, second, firstFailed), working = false))
        assertNull(
            "a turn none of these messages started (another client's) offers no Retry",
            turnRetry(listOf(first.copy(turn = null), second, firstFailed), working = false),
        )
        val cutOff = ChatMessage("restart:e2", Author.Notice, "The backend restarted, so this reply was cut off.")
        assertNull("a restart with two questions waiting can't say which was cut off", turnRetry(listOf(first, second, cutOff), false))
        val answered = ChatMessage("r1", Author.Bot, "done")
        assertEquals(
            "a restart after an answered question means the one asked since",
            TurnRetry("restart:e2", "second", false),
            turnRetry(listOf(first, answered, second, cutOff), false),
        )
    }

    @Test fun `a restart's notice offers Ask again, which says what it does`() {
        show(listOf(asked, ChatMessage("restart:e2", Author.Notice, "The backend restarted, so this reply was cut off.")))
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        compose.onNodeWithText("Ask again").performClick()
        assertEquals(listOf("resend what's the weather? voice=false"), log)
    }

    @Test fun `while the bot works again the failed turn shows no Retry`() {
        show(listOf(asked, failed), stream = SyncStatus(connected = true, working = true))
        compose.onNodeWithText(TURN_FAILED).assertExists()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }
}
