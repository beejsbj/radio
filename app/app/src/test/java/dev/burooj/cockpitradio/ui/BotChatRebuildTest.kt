package dev.burooj.cockpitradio.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.botchat.BotChatLine
import dev.burooj.cockpitradio.botchat.BotChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-290: Bot Chat is rebuilt on the conversation's parts, so moving between a conversation and Bot Chat with the same
 * bot feels like one app. Each test is the proof of one acceptance criterion (see docs/proof/T-290).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class BotChatRebuildTest {
    @get:Rule val compose = createComposeRule()

    private val sent = mutableListOf<String>()
    private var state by mutableStateOf(BotChatFixture.state())

    private var scheme: ColorScheme? = null

    private fun show(initial: BotChatState = BotChatFixture.state(), dark: Boolean = false) {
        state = initial
        compose.setContent {
            RadioTheme(darkTheme = dark) {
                scheme = MaterialTheme.colorScheme
                BotChatContent(BotChatFixture.otto, state, onSend = { sent += it }, onRetry = {}, onBack = {})
            }
        }
        compose.waitForIdle()
    }

    private fun line(id: String, from: Sender, text: String) = BotChatLine(id, from, text, "")
    private val otto = Sender(Sender.Kind.BOT, "otto", "Otto")
    private val librarian = Sender(Sender.Kind.BOT, "librarian", "Librarian")

    // ---- Criterion 1: the conversation's Composer, BotReply, MyBubble and HoldForActions -------------------------

    /** The grep half of the proof: the old field and button are not in the file, and the conversation's parts are. */
    @Test fun `criterion 1 - the old text field and Send button are gone from the source`() {
        val source = File("src/main/java/dev/burooj/cockpitradio/ui/BotChatScreen.kt").readText()
        assertFalse("OutlinedTextField is still in BotChatScreen.kt", "OutlinedTextField" in source)
        assertFalse("a TextButton is still in BotChatScreen.kt", "TextButton" in source)
        assertFalse("the \"Send\" label is still in BotChatScreen.kt", Regex("""Text\("Send"\)""").containsMatchIn(source))
        assertTrue("Bot Chat should draw the conversation's Composer", "Composer(" in source)
        assertTrue("Bot Chat should draw the conversation's list", "Messages(" in source)
    }

    @Test fun `criterion 1 - the composer is the conversation's, not an outlined field with a Send word`() {
        show()
        compose.onNodeWithTag("composer-field").assertExists()
        compose.onAllNodesWithTag("bot-chat-input").assertCountEquals(0)
        // The conversation's send is a round arrow button named Send, never the word as text.
        compose.onAllNodesWithText("Send").assertCountEquals(0)
        compose.onNodeWithContentDescription("Send").assertExists()
        // Bot Chat carries words only (ADR 0006): no + menu to attach to, no microphone.
        compose.onAllNodesWithContentDescription("Attach").assertCountEquals(0)
    }

    @Test fun `criterion 1 - typing and sending through the composer hands the text to the Bot Chat`() {
        show()
        compose.onNodeWithTag("composer-field").performTextInput("Check the globe.")
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("Check the globe."), sent)
        // And the field empties, as in a conversation.
        compose.onNodeWithTag("composer-field").assertExists()
        compose.onAllNodesWithText("Check the globe.").assertCountEquals(0)
    }

    @Test fun `criterion 1 - bot lines and Burooj's are held for actions, notices are not`() {
        show()
        for (id in listOf("bc_102", "bc_103", "bc_108", "bc_101", "c_ask")) compose.onNodeWithTag("hold-$id").assertExists()
        compose.onAllNodesWithTag("hold-bc_105").assertCountEquals(0) // the Hermes Agent notice
    }

    @Test fun `criterion 1 - a bot's line is a full-width reply, not a card in a narrow bubble`() {
        show()
        // 400 dp wide, 16 dp of list padding each side: a conversation's reply fills the 368 dp between.
        compose.onNodeWithTag("hold-bc_103").assertWidthIsAtLeast(360.dp)
    }

    private fun buroojBubble(dark: Boolean) {
        show(dark = dark)
        val image = compose.onRoot().captureToImage()
        val words = compose.onNodeWithText("Ask Librarian when the atlas is due.").getUnclippedBoundsInRoot()
        // 4 dp left of his words is inside the bubble's 12 dp padding; the screen is xhdpi, 2 px to the dp.
        val x = ((words.left.value - 4f) * 2f).toInt()
        val y = (((words.top.value + words.bottom.value) / 2f) * 2f).toInt()
        val pixel = image.asAndroidBitmap().getPixel(x, y)
        val colors = scheme!!
        assertEquals("dark=$dark: Burooj's bubble is surfaceContainerHigh, as in a conversation", colors.surfaceContainerHigh.toArgb(), pixel)
        assertTrue("dark=$dark: not the accent container it was", pixel != colors.primaryContainer.toArgb())
    }

    @Test fun `criterion 1 - Burooj's line is the conversation's neutral bubble in light`() = buroojBubble(dark = false)

    @Test fun `criterion 1 - Burooj's line is the conversation's neutral bubble in dark`() = buroojBubble(dark = true)

    // ---- Criterion 2: each other bot's BotFace (24 dp) beside its name ---------------------------------------------

    @Test fun `criterion 2 - another bot's line shows its 24 dp face beside its name, and no robot emoji`() {
        show()
        val header = compose.onNodeWithTag("speaker-bc_103", useUnmergedTree = true)
        header.assertExists()
        val face = compose.onNodeWithTag("speaker-face-bc_103", useUnmergedTree = true)
        face.assertWidthIsEqualTo(24.dp)
        face.assertHeightIsEqualTo(24.dp)
        val name = compose.onNodeWithText("Librarian", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val box = face.getUnclippedBoundsInRoot()
        assertTrue("the face is left of the name ($box, $name)", box.right <= name.left + 0.5f.dp)
        assertTrue("on the same line", kotlin.math.abs((box.top + box.bottom).value / 2 - (name.top + name.bottom).value / 2) < 6f)
        compose.onAllNodesWithText("🤖", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    // Round 2 (review B1): a header on every change of speaker, this bot's lines included, so a line is never read as the
    // words of the bot above it. Consecutive lines from one bot share one.

    private fun header(id: String) = hasAnyAncestor(hasTestTag("speaker-$id"))

    @Test fun `round 2 - Otto speaking right after another bot has his own header`() {
        show(BotChatFixture.turns())
        // "Then I will remind you on Thursday." is Otto's, under his own face and name, not the Librarian's.
        compose.onNodeWithTag("speaker-t3", useUnmergedTree = true).assertExists()
        compose.onNode(header("t3") and hasText("Otto"), useUnmergedTree = true).assertExists()
        compose.onNode(header("t2") and hasText("Librarian"), useUnmergedTree = true).assertExists()
        compose.onNode(header("t6") and hasText("Otto"), useUnmergedTree = true).assertExists() // "Thanks, both." after Klaw
        compose.onNodeWithTag("speaker-face-t3", useUnmergedTree = true).assertWidthIsEqualTo(24.dp)
    }

    @Test fun `round 2 - consecutive lines from one bot share one header`() {
        show(BotChatFixture.turns())
        compose.onNodeWithTag("speaker-t4", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("speaker-t5", useUnmergedTree = true).assertCountEquals(0) // Klaw's second line
        compose.onAllNodesWithTag("speaker-face-t5", useUnmergedTree = true).assertCountEquals(0)
        // Burooj's own line carries no header, and a line of his between two of one bot's brings its header back.
        compose.onAllNodesWithTag("speaker-t1", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun `round 2 - in the fixture Otto's replies after Burooj and the Librarian are each headed once`() {
        show()
        for (id in listOf("bc_102", "bc_103", "bc_108")) compose.onNodeWithTag("speaker-$id", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("Otto", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithText("Librarian", useUnmergedTree = true).assertCountEquals(1)
    }

    private fun nameColour(id: String, name: String): androidx.compose.ui.graphics.Color {
        val node = compose.onNode(header(id) and hasText(name), useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.runOnUiThread { node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        return layouts.first().layoutInput.style.color
    }

    private fun accentOf(id: String, name: String) =
        scheme!!.withAccent(botColor(Bot(id, name, null, null, null, false))).primary

    @Test fun `round 2 - each bot's name is in its own accent, readable on the page, in light`() = accents(dark = false)

    @Test fun `round 2 - each bot's name is in its own accent, readable on the page, in dark`() = accents(dark = true)

    private fun accents(dark: Boolean) {
        show(BotChatFixture.turns(), dark = dark)
        val librarian = nameColour("t2", "Librarian")
        val klaw = nameColour("t4", "Klaw")
        assertEquals("Librarian's name is its accent (the colour its face uses)", accentOf("librarian", "Librarian"), librarian)
        assertEquals("Klaw's name is its accent", accentOf("klaw", "Klaw"), klaw)
        assertTrue("two bots, two colours", librarian != klaw)
        for (c in listOf(librarian, klaw, nameColour("t3", "Otto"))) {
            assertTrue("$c reads on the page: ${contrast(c, scheme!!.background)}", contrast(c, scheme!!.background) >= 4.5f)
        }
    }

    // ---- Criterion 3: follow the end only while Burooj is there, and jump to latest --------------------------------

    private fun many(n: Int) = BotChatState(
        lines = (1..n).map { line("m$it", if (it % 3 == 0) Sender.Burooj else otto, "line $it") },
        loading = false, connected = true,
    )

    @Test fun `criterion 3 - at the end, a new line is followed`() {
        compose.mainClock.autoAdvance = true
        show(many(40))
        compose.onNodeWithText("line 40").assertIsDisplayed()
        state = many(41)
        compose.waitForIdle()
        compose.onNodeWithText("line 41").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest").assertCountEquals(0)
    }

    @Test fun `criterion 3 - reading back, a new line leaves the list where it is, and Jump to latest returns`() {
        show(many(40))
        compose.onNodeWithText("line 40").assertIsDisplayed()
        // Burooj scrolls back to read.
        repeat(3) { compose.onNodeWithTag("messages").performTouchInput { swipeDown() } }
        compose.waitForIdle()
        compose.onAllNodesWithText("line 40").assertCountEquals(0)
        state = many(43)
        compose.waitForIdle()
        compose.onAllNodesWithText("line 43").assertCountEquals(0)
        compose.onAllNodesWithText("line 40").assertCountEquals(0)
        compose.onNodeWithContentDescription("Jump to latest").assertIsDisplayed()
        compose.onNodeWithContentDescription("Jump to latest").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("line 43").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Jump to latest").assertCountEquals(0)
    }

    // ---- Criterion 4: long-press actions and Markdown, as in a conversation ----------------------------------------

    private val marked = BotChatState(
        lines = listOf(
            line("a1", Sender.Burooj, "What is on today?"),
            line("a2", otto, "Two things:\n\n- **2:30** call with Rose\n- 4:00 dentist"),
            line("a3", librarian, "The **atlas** is due *Friday*."),
        ),
        loading = false, connected = true,
    )

    @Test fun `criterion 4 - holding a bot's line opens the actions sheet`() {
        show(marked)
        compose.onNodeWithTag("hold-a2").performTouchInput { longClick() }
        compose.waitForIdle()
        listOf("Copy", "Select text", "Share").forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test fun `criterion 4 - holding Burooj's line opens it too`() {
        show(marked)
        compose.onNodeWithTag("hold-a1").performTouchInput { longClick() }
        compose.waitForIdle()
        listOf("Copy", "Select text", "Share").forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test fun `criterion 4 - a bot's Markdown is drawn, not shown as source, in a reply from another bot too`() {
        show(marked)
        compose.onAllNodesWithText("**", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("*Friday*", substring = true).assertCountEquals(0)
        compose.onNodeWithText("2:30", substring = true).assertExists()
        compose.onNodeWithText("The atlas is due Friday.", substring = true).assertExists()
    }

    @Test fun `criterion 4 - Select text on a bot's line shows it rendered, with no asterisks`() {
        show(marked)
        compose.onNodeWithTag("hold-a3").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Select text").performClick()
        compose.waitForIdle()
        val inSelection = hasAnyAncestor(hasTestTag("select-text"))
        compose.onAllNodes(inSelection and hasText("**", substring = true)).assertCountEquals(0)
        compose.onAllNodes(inSelection and hasText("atlas", substring = true)).assertCountEquals(1)
    }

    @Test fun `criterion 4 - the sheet's preview of a bot's list reply drops the dashes`() {
        show(marked)
        compose.onNodeWithTag("hold-a2").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Two things: 2:30 call with Rose 4:00 dentist").assertExists()
    }
}
