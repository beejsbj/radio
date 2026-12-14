package dev.burooj.cockpitradio.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.CompositionLocalProvider
import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Draft
import dev.burooj.cockpitradio.conversation.MessageAttachment
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** T-223: the attach button, the previews before sending, and attachments in the conversation, drawn by Compose. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
// A drawn photo needs real bitmaps, which only native graphics gives.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentsScreenTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, null, null, true)
    private val photo = StagedAttachment("lamp.jpg", "image/jpeg", 120_000, "/files/a1")
    private val pdf = StagedAttachment("bill.pdf", "application/pdf", 3 * 1024 * 1024, "/files/a2")

    private fun show(
        messages: List<ChatMessage> = emptyList(),
        draft: Draft = Draft(),
        onSend: (String) -> Unit = {},
        onPickPhoto: () -> Unit = {},
        onTakePhoto: () -> Unit = {},
        onPickFile: () -> Unit = {},
        onRemove: (String) -> Unit = {},
        onDismiss: () -> Unit = {},
        image: suspend (MessageAttachment) -> ImageBitmap? = { null },
    ) = compose.setContent {
        RadioTheme {
            CompositionLocalProvider(LocalAttachmentImages provides image) {
                ConversationContent(
                    bot = otto, messages = messages, stream = SyncStatus(),
                    onSend = onSend, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {},
                    draft = draft, onPickPhoto = onPickPhoto, onTakePhoto = onTakePhoto, onPickFile = onPickFile,
                    onRemoveAttachment = onRemove, onDismissNotice = onDismiss,
                )
            }
        }
    }

    @Test fun `the attach button offers a photo, the camera and a file`() {
        val picked = mutableListOf<String>()
        show(onPickPhoto = { picked += "photo" }, onTakePhoto = { picked += "camera" }, onPickFile = { picked += "file" })

        compose.onNodeWithContentDescription("Attach").performClick()
        compose.onNodeWithText("Photo").assertExists()
        compose.onNodeWithText("Camera").assertExists()
        compose.onNodeWithText("File").assertExists()
        compose.onNodeWithText("Camera").performClick()
        compose.onNodeWithContentDescription("Attach").performClick()
        compose.onNodeWithText("File").performClick()
        compose.onNodeWithContentDescription("Attach").performClick()
        compose.onNodeWithText("Photo").performClick()

        assertEquals(listOf("camera", "file", "photo"), picked)
    }

    @Test fun `files attached to the draft are shown before sending, each with a way to take it out`() {
        val removed = mutableListOf<String>()
        show(draft = Draft(attachments = listOf(photo, pdf)), onRemove = { removed += it })

        compose.onNodeWithText("lamp.jpg").assertExists() // no picture to draw here, so its name
        compose.onNodeWithText("bill.pdf").assertExists()
        compose.onNodeWithText("3.0 MB").assertExists()
        compose.onNodeWithContentDescription("Remove bill.pdf").performClick()

        assertEquals(listOf("/files/a2"), removed)
    }

    @Test fun `send is off for nothing, and on for a file alone or for words`() {
        var draft by mutableStateOf(Draft())
        compose.setContent {
            RadioTheme { ConversationContent(otto, emptyList(), SyncStatus(), {}, { _, _ -> }, {}, {}, {}, draft = draft) }
        }
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()

        draft = Draft(attachments = listOf(pdf))
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
    }

    @Test fun `sending with only a file passes empty words on`() {
        val sent = mutableListOf<String>()
        show(draft = Draft(attachments = listOf(pdf)), onSend = { sent += it })

        compose.onNodeWithContentDescription("Send").performClick()

        assertEquals(listOf(""), sent)
    }

    @Test fun `a refusal is said in plain words and tapping it dismisses it`() {
        var dismissed = 0
        show(draft = Draft(notice = "That file is over 20 MB, which is the most Radio sends."), onDismiss = { dismissed++ })

        compose.onNodeWithText("That file is over 20 MB, which is the most Radio sends.").performClick()

        assertEquals(1, dismissed)
    }

    @Test fun `a share's words land in the composer`() {
        show(draft = Draft(prefill = "Look\nhttps://example.com/a"))
        compose.waitForIdle()
        compose.onNodeWithText("Look\nhttps://example.com/a").assertExists()
    }

    @Test fun `a sent message shows its photo and its file in the conversation, and no empty bubble for a file alone`() {
        val bitmap = ImageBitmap(40, 40)
        val message = ChatMessage(
            "m1", Author.Burooj, "what is this?",
            attachments = listOf(
                MessageAttachment("lamp.jpg", "image/jpeg", 120_000, remoteId = "a_1", key = "m1/0"),
                MessageAttachment("bill.pdf", "application/pdf", 3 * 1024 * 1024, remoteId = "a_2", key = "m1/1"),
            ),
        )
        val fileOnly = ChatMessage("m2", Author.Burooj, "", attachments = listOf(MessageAttachment("notes.txt", "text/plain", 20, remoteId = "a_3", key = "m2/0")))
        show(messages = listOf(message, fileOnly), image = { bitmap })
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Photo: lamp.jpg").assertExists()
        compose.onNodeWithText("bill.pdf").assertExists()
        compose.onNodeWithText("what is this?").assertExists()
        compose.onNodeWithText("notes.txt").assertExists()
    }

    @Test fun `a photo the backend no longer has says so, by name`() {
        val message = ChatMessage(
            "m1", Author.Burooj, "",
            attachments = listOf(MessageAttachment("lamp.jpg", "image/jpeg", 120_000, remoteId = "a_1", key = "m1/0")),
        )
        show(messages = listOf(message), image = { null })
        compose.waitForIdle()

        compose.onNodeWithText("lamp.jpg").assertExists()
        compose.onNodeWithText("117 KB · not kept any more").assertExists()
    }
}
