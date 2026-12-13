package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversation the screen shows, built from the fake backend's recorded stream. */
class TranscriptTest {
    private val backend = FakeBackend.fromFixtures()

    @Test fun `the bot list comes from the backend`() = runTest {
        assertEquals(listOf("Cook", "Hermes", "Otto", "Rose"), backend.listBots().map { it.name })
    }

    @Test fun `a streamed reply grows in place, in one message, then completes`() = runTest {
        val start = Transcript().sending("c1", "say hi in five words")
        val states = backend.events("otto", StreamCursor(null, 0)).toList().runningFold(start) { t, e -> t.apply(e) }

        val botViews = states.mapNotNull { state -> state.messages.singleOrNull { it.author == Author.Bot } }
        // Each step shows the same message with more of the reply.
        assertEquals(1, botViews.map { it.id }.distinct().size)
        assertEquals(
            listOf("Hi", "Hi there,", "Hi there, Burooj!"),
            botViews.map { it.text }.distinct(),
        )
        assertTrue(botViews.first().streaming)

        val end = states.last()
        assertEquals(listOf(Author.Burooj, Author.Bot), end.messages.map { it.author })
        assertEquals("say hi in five words", end.messages[0].text)
        assertEquals(Delivery.Sent, end.messages[0].delivery)
        assertEquals("Hi there, Burooj!", end.messages[1].text)
        assertFalse(end.messages[1].streaming)
        assertFalse(end.working)
        assertEquals(9L, end.lastSeq)
    }

    @Test fun `the bot is shown working from turn start until the turn completes`() = runTest {
        val states = backend.events("otto", StreamCursor(null, 0)).toList().runningFold(Transcript()) { t, e -> t.apply(e) }
        // The first step is the stream opening; the turn starts at the third event.
        assertEquals(listOf(false, false, false, true, true, true, true, true, false, false, false), states.map { it.working })
    }

    @Test fun `replaying the same stream after a reconnect changes nothing`() = runTest {
        val events = backend.events("otto", StreamCursor(null, 0)).toList()
        val once = events.fold(Transcript()) { t, e -> t.apply(e) }
        val twice = events.fold(once) { t, e -> t.apply(e) }
        assertEquals(once.messages, twice.messages)
    }

    @Test fun `a reply captured from Hermes Agent grows in place across its partials`() = runTest {
        // contract/fixtures/v0/captured-otto-count-to-twenty.sse: Otto's real stream on bjslab.
        val captured = FakeBackend.fromFixtures("captured-otto-count-to-twenty.sse")
        val start = Transcript().sending("proof-814a2985", "count from one to twenty in words, one per line")
        val states = captured.events("otto", StreamCursor(null, 0)).toList().runningFold(start) { t, e -> t.apply(e) }

        val growing = states.mapNotNull { state -> state.messages.singleOrNull { it.author == Author.Bot } }
            .filter { it.streaming }.map { it.text }.distinct()
        assertTrue("expected several partials, got ${growing.size}", growing.size >= 3)
        growing.zipWithNext().forEach { (before, after) ->
            assertTrue("\"$after\" should extend \"$before\"", after.startsWith(before) && after.length > before.length)
        }
        assertFalse(growing.any { it.contains("▉") })
        val end = states.last().messages.single { it.author == Author.Bot }
        assertEquals((listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven",
            "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")).joinToString("\n"), end.text)
        assertFalse(end.streaming)
        assertFalse(states.last().working)
    }

    @Test fun `the cursor keeps the epoch its seq counts in`() {
        val t = Transcript()
            .apply(ConversationEvent.StreamOpened(0, "otto", "e1", restarted = false))
            .apply(ConversationEvent.Working(3, "otto", working = true))

        assertEquals(StreamCursor("e1", 3), t.cursor)
    }

    @Test fun `a backend restart mid-turn ends the turn and says the reply was cut off`() {
        val midTurn = Transcript()
            .apply(ConversationEvent.StreamOpened(0, "otto", "e1", restarted = false))
            .apply(ConversationEvent.TurnStarted(3, "otto", "t1", "c1"))
            .apply(ConversationEvent.BotText(4, "otto", "m1", "t1", "Hi th", complete = false))

        val after = midTurn.apply(ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true))

        assertFalse(after.working)
        assertFalse(after.messages.single { it.author == Author.Bot }.streaming)
        assertEquals("Hi th", after.messages.single { it.author == Author.Bot }.text)
        assertEquals(1, after.messages.count { it.author == Author.Notice })
        assertEquals(StreamCursor("e2", 0), after.cursor)
        // Opening again in the same epoch says nothing more.
        assertEquals(after.messages, after.apply(ConversationEvent.StreamOpened(0, "otto", "e2", restarted = false)).messages)
    }

    @Test fun `a failed or cancelled turn is shown plainly, once`() {
        for ((outcome, word) in listOf("failure" to "failed", "cancelled" to "cancelled")) {
            val events = listOf(
                ConversationEvent.TurnStarted(1, "otto", "t1", "c1"),
                ConversationEvent.TurnCompleted(2, "otto", "t1", outcome),
            )
            val once = events.fold(Transcript()) { t, e -> t.apply(e) }
            val twice = events.fold(once) { t, e -> t.apply(e) }

            assertFalse(once.working)
            val notice = once.messages.single { it.author == Author.Notice }
            assertTrue("\"${notice.text}\" should say $word", notice.text.contains(word))
            assertEquals(once.messages, twice.messages)
        }
        val ok = Transcript().apply(ConversationEvent.TurnCompleted(2, "otto", "t1", "success"))
        assertTrue(ok.messages.none { it.author == Author.Notice })
    }

    @Test fun `Hermes Agent's streaming cursor is not shown as text`() {
        assertEquals("ready", Transcript.cleanStreamingText("ready ▉"))
        assertEquals("ready", Transcript.cleanStreamingText("ready"))
    }
}
