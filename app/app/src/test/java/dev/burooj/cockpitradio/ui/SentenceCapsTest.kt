package dev.burooj.cockpitradio.ui

import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.botchat.BotChatState
import dev.burooj.cockpitradio.conversation.Draft
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-288, criterion 3: the composer and Bot Chat's input ask the keyboard to capitalise the start of a sentence.
 * It reads the real thing: the `EditorInfo` the focused field hands the keyboard. (Burooj checks Gboard on the
 * phone; the emulator's keyboard doesn't show it.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class SentenceCapsTest {
    @get:Rule val compose = createComposeRule()

    private var view: View? = null

    private fun editorInfoAfterFocus(tag: String): EditorInfo {
        compose.onNodeWithTag(tag).performClick()
        compose.waitForIdle()
        val info = EditorInfo()
        checkNotNull(view).onCreateInputConnection(info)
        return info
    }

    private fun assertSentenceCaps(info: EditorInfo) {
        assertTrue("a text field", info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT)
        assertTrue(
            "asks for capital letters at the start of a sentence (inputType 0x${info.inputType.toString(16)})",
            info.inputType and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0,
        )
    }

    @Test fun `the composer asks for sentence capitals`() {
        compose.setContent {
            view = LocalView.current
            RadioTheme {
                Composer(
                    Bot("otto", "Otto", null, null, null, true), Draft(), onSend = {}, onPickPhoto = {}, onTakePhoto = {}, onPickFile = {},
                    onRemoveAttachment = {}, onDismissNotice = {}, onDraftTextTaken = {}, voice = VoiceMessages.None,
                )
            }
        }
        assertSentenceCaps(editorInfoAfterFocus("composer-field"))
    }

    @Test fun `Bot Chat's input, the same composer, asks for sentence capitals`() {
        compose.setContent {
            view = LocalView.current
            RadioTheme { BotChatContent(BotChatFixture.otto, BotChatFixture.state(), onSend = {}, onRetry = {}, onBack = {}) }
        }
        assertSentenceCaps(editorInfoAfterFocus("composer-field"))
    }
}
