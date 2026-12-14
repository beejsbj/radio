package dev.burooj.cockpitradio.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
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

/** What the review of T-269 slice 1 (PR #49) asked of the copy button and the entrance rule. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ChatLookReviewTest {
    @get:Rule val compose = createComposeRule()

    private val code = "fun ship() = deploy()"

    private fun showCode() {
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme { Box(Modifier.padding(top = 40.dp)) { Markdown("```kotlin\n$code\n```") } } }
        compose.mainClock.advanceTimeByFrame()
    }

    private fun clipboardText(): String? = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    @Test fun `the copy button takes a tap anywhere in its 48 by 48 dp target, below the 32 dp header too`() {
        showCode()
        // The header is 32 dp tall and the label is centred in it; the button sits right of the label. Compose
        // already catches taps up to 8 dp outside a target under 48 dp, so a 48x32 button still answers at 40 dp
        // below the header's top (measured on b990089); 44 dp is inside a 48 dp square and outside that margin.
        val label = compose.onNodeWithText("kotlin").getBoundsInRoot()
        val x = label.right + 24.dp
        val y = (label.top + label.bottom) / 2 + 28.dp
        compose.onRoot().performTouchInput { click(Offset(x.toPx(), y.toPx())) }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(code, clipboardText())
        compose.onNodeWithContentDescription("Copied").assertExists()
    }

    @Test fun `a second copy restarts the check's 1_2 s`() {
        showCode()
        // The state is read after every step: without those reads the old timer's clearing went unseen here,
        // although a probe of b990089 showed it clearing 1.2 s after the first tap.
        compose.onNodeWithContentDescription("Copy code").performClick()
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.onNodeWithContentDescription("Copied").performClick()
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.mainClock.advanceTimeBy(1_000) // 2 s after the first tap, 1 s after the second
        compose.onNodeWithContentDescription("Copied").assertExists()
        compose.mainClock.advanceTimeBy(COPIED_MS)
        compose.onNodeWithContentDescription("Copy code").assertExists()
    }

    private fun msg(id: String) = ChatMessage(id, Author.Bot, id)

    @Test fun `a conversation that opens empty fades in its first message`() {
        val state = ArrivalState()
        assertEquals(emptySet<String>(), state.update(emptyList()))
        assertEquals(setOf("m1"), state.update(listOf(msg("m1"))))
    }

    @Test fun `new messages still fade in after the oldest message shown at opening is deleted`() {
        val state = ArrivalState()
        assertEquals(emptySet<String>(), state.update(listOf(msg("h1"), msg("h2"))))
        assertEquals(setOf("r1"), state.update(listOf(msg("h2"), msg("r1"))))
    }
}
