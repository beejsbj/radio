package dev.burooj.cockpitradio.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.ui.markdown.COPIED_MS
import dev.burooj.cockpitradio.ui.markdown.Markdown
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T-269 slice 1's behaviour, beside the screenshots: the code block's copy button and which rows fade in. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ChatLookTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `copy puts the code on the clipboard and shows a check for a moment`() {
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme { Markdown("```kotlin\nfun ship() = deploy()\n```") } }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Copy code").performClick()
        compose.mainClock.advanceTimeByFrame()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        assertEquals("fun ship() = deploy()", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.mainClock.advanceTimeBy(COPIED_MS + 100)
        compose.onNodeWithContentDescription("Copy code").assertExists()
    }

    private fun msg(id: String) = ChatMessage(id, Author.Bot, id)

    @Test fun `only messages that arrive while the list is open fade in, never history`() {
        val state = ArrivalState()
        // Before the stored copy is read the list is empty, and that isn't the opening; what it shows first is history.
        assertEquals(emptySet<String>(), state.update(emptyList(), loaded = false))
        assertEquals(emptySet<String>(), state.update(listOf(msg("h1"), msg("h2"))))
        // A reply arrives at the end: it fades in.
        assertEquals(setOf("r1"), state.update(listOf(msg("h1"), msg("h2"), msg("r1"))))
        // An older page lands above: those rows are history, and the reply stays an arrival.
        assertEquals(setOf("r1"), state.update(listOf(msg("o1"), msg("o2"), msg("h1"), msg("h2"), msg("r1"))))
    }
}
