package dev.burooj.cockpitradio.tools

import android.content.Context
import android.content.pm.PackageManager
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.getFreshWindows
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.BoundsData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.MultiWindowResult
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData
import com.danielealbano.androidremotecontrolmcp.services.notifications.NotificationActionData
import com.danielealbano.androidremotecontrolmcp.services.notifications.NotificationData
import com.danielealbano.androidremotecontrolmcp.services.notifications.NotificationProvider
import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Questions
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class PhoneJudgeTest {
    private var askFirst = true
    private var readable = true
    private var nodes = emptyList<AccessibilityNodeData>()

    private var sender = "Tom Example"
    private val notification
        get() =
            NotificationData(
                "n1", "test.chat", "Chat", sender, "are you there", null, null, 0, isOngoing = false, isClearable = true, null, null,
                listOf(NotificationActionData("a1", 0, "Reply", acceptsText = true)),
            )

    private val apps = mockk<PackageManager> { every { getApplicationInfo(any<String>(), any<Int>()) } throws PackageManager.NameNotFoundException() }
    private val context =
        mockk<Context> {
            every { packageName } returns "test.radio"
            every { packageManager } returns apps
            every { getSharedPreferences(any(), any()) } returns mockk { every { getBoolean(any(), any()) } answers { askFirst } }
        }
    private val notifications =
        mockk<NotificationProvider> {
            every { isReady() } returns true
            coEvery { getNotifications(any(), any()) } answers { listOf(notification) }
        }
    private val judge =
        PhoneJudge(
            context,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true) { every { notificationProvider } returns notifications },
            Questions(),
        )

    @BeforeEach
    fun showTheScreen() {
        mockkStatic(::getFreshWindows)
        every { getFreshWindows(any(), any(), any()) } answers {
            if (!readable) throw McpToolException.ActionFailed("no window")
            val tree = AccessibilityNodeData(id = "root", bounds = BoundsData(0, 0, 100, 1000), visible = true, children = nodes)
            MultiWindowResult(listOf(WindowData(windowId = 1, windowType = "APPLICATION", packageName = "test.chat", tree = tree)))
        }
    }

    @AfterEach
    fun forget() = unmockkAll()

    private fun node(
        id: String,
        text: String,
        top: Int = 500,
        editable: Boolean = false,
        under: String? = null,
    ) = AccessibilityNodeData(
        id = id,
        text = text.takeIf { under == null },
        bounds = BoundsData(0, top, 100, top + 50),
        clickable = true,
        editable = editable,
        visible = true,
        children = if (under == null) emptyList() else listOf(line("$id-title", text, top), line("$id-under", under, top)),
    )

    private fun line(
        id: String,
        text: String,
        top: Int,
    ) = AccessibilityNodeData(id = id, text = text, bounds = BoundsData(0, top, 100, top + 50), visible = true)

    private fun args(vararg all: Pair<String, String>) = JsonObject(all.associate { (name, value) -> name to JsonPrimitive(value) })

    private suspend fun click(harmless: Boolean?) = judge.judge("click_node", args("node_id" to "b"), CallerKnows(harmless))

    private suspend fun tap(harmless: Boolean?) =
        judge.judge("tap", JsonObject(mapOf("x" to JsonPrimitive(50), "y" to JsonPrimitive(520))), CallerKnows(harmless))

    private fun Verdict.asked() = this as Verdict.Ask

    @Test
    fun `a label no list knows is asked about when the engine doesn't call it harmless`() =
        runTest {
            nodes = listOf(node("b", "Zorble the frint", under = "All of it, on every phone you ever had"))
            for (verdict in listOf(click(harmless = false), tap(harmless = false))) {
                assertTrue(verdict.asked().question.startsWith("Tap “Zorble the frint” in "))
            }
            for (harmless in listOf(true, null)) {
                assertEquals(Verdict.Free, click(harmless))
                assertEquals(Verdict.Free, tap(harmless))
            }
        }

    @Test
    fun `a risky row with a line under it is asked about, whatever anybody says`() =
        runTest {
            nodes = listOf(node("b", "Empty trash", under = "Everything in it is gone for good after that"))
            for (harmless in listOf(true, false, null)) {
                assertTrue(click(harmless) is Verdict.Ask, "$harmless")
                assertTrue(tap(harmless) is Verdict.Ask, "$harmless")
            }
        }

    @Test
    fun `with asking first off, only a tap nobody vouches for is still asked about`() =
        runTest {
            askFirst = false
            nodes = listOf(node("b", "Send"))
            assertTrue(click(harmless = false) is Verdict.Ask)
            assertEquals(Verdict.Free, click(harmless = true))
            assertEquals(Verdict.Free, click(harmless = null))
        }

    @Test
    fun `what can't be seen isn't tapped, unless somebody vouches for it`() =
        runTest {
            nodes = listOf(node("other", "Close"))
            assertTrue(click(harmless = false) is Verdict.Refuse)
            readable = false
            assertTrue(click(harmless = false) is Verdict.Refuse)
            assertTrue(tap(harmless = false) is Verdict.Refuse)
            askFirst = false
            assertTrue(tap(harmless = false) is Verdict.Refuse)
        }

    @Test
    fun `a text field only gets the cursor`() =
        runTest {
            nodes = listOf(node("b", "Send", editable = true))
            assertEquals(Verdict.Free, click(harmless = false))
        }

    @Test
    fun `neither the draft nor the lines under a title are said out loud`() =
        runTest {
            nodes = listOf(node("f", "the doctor called", top = 300, editable = true), node("b", "Send"))
            val send = click(harmless = true).asked()
            assertTrue("the doctor called" in send.question)
            assertFalse("doctor" in send.aloud.orEmpty(), send.aloud)
            assertTrue("Send" in send.aloud.orEmpty(), send.aloud)

            nodes = listOf(node("b", "Old scans", under = "Deletes the ones from the clinic"))
            val wipe = click(harmless = null).asked()
            assertTrue("clinic" in wipe.question)
            assertFalse("clinic" in wipe.aloud.orEmpty(), wipe.aloud)
        }

    @Test
    fun `a yes is about the same thing while a line ticks, and not once the draft has changed`() =
        runTest {
            fun show(
                left: String,
                draft: String,
            ) {
                nodes = listOf(node("f", draft, top = 300, editable = true), node("b", "Zorble", under = left))
            }
            show("3 minutes left", "hi")
            val before = click(harmless = false).asked().target
            show("2 minutes left", "hi")
            assertEquals(before, click(harmless = false).asked().target)
            show("2 minutes left", "bye")
            assertFalse(before == click(harmless = false).asked().target)
        }

    @Test
    fun `a reply says back the name he said himself, and otherwise that the screen has it`() =
        runTest {
            suspend fun reply(whom: String?) =
                judge.judge("notification_reply", args("action_id" to "a1", "text" to "on my way"), CallerKnows(whom = whom)).asked()
            assertEquals("Reply “on my way” to Tom Example?", reply("Tom Example").aloud)
            assertEquals("Reply “on my way” to tom example?", reply("tom example").aloud)
            assertEquals("Reply “on my way”? The screen shows who it is for.", reply(null).aloud)
            for (whom in listOf("Tom", null)) assertEquals("Reply “on my way” to Chat, Tom Example?", reply(whom).question)
        }

    /** Otherwise he would say yes to "Tom", and a whole group would get it. */
    @ParameterizedTest
    @CsvSource(
        "Tom, Tom Example", "Tom, Surprise for Tom", "Tom, Tom Plumber", "Tom, Tom Birthday Surprise", "mum, Sam Mum", "Tom, 'Tom, Anna'", "Tom, Tom & Anna", "Tom, Hiking: Tom",
        "Tom Example, Tom Example (work)", "José, Jose Example",
    )
    fun `a name that is only a part of the sender's is not said as if it were all of it`(
        whom: String,
        from: String,
    ) = runTest {
        sender = from
        val asked = judge.judge("notification_reply", args("action_id" to "a1", "text" to "on my way"), CallerKnows(whom = whom)).asked()
        assertEquals("Reply “on my way” to somebody with “$whom” in the name? The screen shows who.", asked.aloud)
        assertTrue(from in asked.question)
    }

    /** Erik isn't in "Eric Example", so nothing is said of the name, though it sounds the same. */
    @Test
    fun `a name that isn't in the sender's at all is left to the screen`() =
        runTest {
            sender = "Eric Example"
            val asked = judge.judge("notification_reply", args("action_id" to "a1", "text" to "on my way"), CallerKnows(whom = "Erik")).asked()
            assertEquals("Reply “on my way”? The screen shows who it is for.", asked.aloud)
        }

    /** "I'm late to Tom" may be for Tom, so he has to look, also when he turned the questions before sending off. */
    @Test
    fun `a reply that may be for somebody else is always asked about, and says to look`() =
        runTest {
            suspend fun reply(harmless: Boolean?) =
                judge.judge("notification_reply", args("action_id" to "a1", "text" to "I'm late to Tom"), CallerKnows(harmless = harmless))
            sender = "Anna Example"
            for (setting in listOf(true, false)) {
                askFirst = setting
                val asked = reply(harmless = false).asked()
                assertEquals("Reply “I'm late to Tom” to Chat, Anna Example?", asked.question)
                assertEquals("Reply “I'm late to Tom”? I'm not sure who that is for. The screen shows who gets it.", asked.aloud)
            }
            assertEquals(Verdict.Free, reply(harmless = null))
        }

    /** Some apps give a screen reader the whole row of a chat as one label, message and all. */
    @ParameterizedTest
    @ValueSource(strings = ["Mia, the doctor called, 9:41", "Mia the doctor called", "Unread message from Mia about what the doctor said"])
    fun `a message in the name of a row is shown and not said`(label: String) =
        runTest {
            nodes = listOf(node("b", "Mia", under = "the doctor called").copy(contentDescription = label))
            for (verdict in listOf(click(harmless = false).asked(), tap(harmless = false).asked())) {
                assertTrue("doctor" in verdict.question, verdict.question)
                assertEquals("Tap what the screen shows in test.chat?", verdict.aloud)
            }
        }

    @Test
    fun `a picture's name and the title are both in the question`() =
        runTest {
            val row = node("b", "Leave group", under = "You can come back")
            nodes = listOf(row.copy(children = listOf(line("icon", "", 500).copy(text = null, contentDescription = "Info")) + row.children))
            val asked = click(harmless = false).asked()
            assertEquals("Tap “Info, Leave group” in test.chat?", asked.question)
            assertEquals("Info, Leave group", asked.tapped)
        }
}
