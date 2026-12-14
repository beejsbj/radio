package dev.burooj.cockpitradio.ui.feed

import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.ui.BotPresence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** T-269 wave 2: a turn's tools fold into one work-log row, and the activity row says what the bot is doing. */
class FeedTest {
    private fun tool(id: String, label: String, at: String, running: Boolean = false, turn: String? = "t1") =
        ChatMessage(id, Author.Bot, label, streaming = running, kind = MessageKind.Tool, at = at, turnId = turn)

    private val you = ChatMessage("u1", Author.Burooj, "deploy it", at = "2026-12-14T10:00:00Z")

    @Test fun `consecutive tools of a turn fold into one row, keyed by the first`() {
        val rows = feedRows(listOf(
            you,
            tool("k1", "is reading deploy.log…", "2026-12-14T10:00:01Z"),
            tool("k2", "is running kubectl rollout status…", "2026-12-14T10:00:20Z"),
            ChatMessage("r1", Author.Bot, "Shipped.", at = "2026-12-14T10:03:13Z", turnId = "t1"),
        ))
        assertEquals(listOf("u1", "work:k1", "r1"), rows.map { it.key })
        val log = rows[1] as WorkLog
        assertEquals(listOf("k1", "k2"), log.steps.map { it.id })
        assertEquals("Worked for 3m 12s", workTitle(log, Instant.parse("2026-12-14T11:00:00Z")))
        assertEquals("2 steps", stepCount(log))
    }

    @Test fun `a running step makes the fold tick from its first step`() {
        val log = feedRows(listOf(you, tool("k1", "is running ls…", "2026-12-14T10:00:00Z", running = true))).last() as WorkLog
        assertTrue(log.running)
        assertEquals("Working for 12s", workTitle(log, Instant.parse("2026-12-14T10:00:12Z")))
        assertEquals(StepState.Running, log.steps.single().state)
    }

    @Test fun `tools of different turns don't fold together`() {
        val rows = feedRows(listOf(tool("a", "is x…", "2026-12-14T10:00:00Z", turn = "t1"), tool("b", "is y…", "2026-12-14T10:00:01Z", turn = "t2")))
        assertEquals(listOf("work:a", "work:b"), rows.map { it.key })
    }

    @Test fun `when the turn failed, its last step is the failed one`() {
        val log = feedRows(listOf(
            tool("k1", "is reading a…", "2026-12-14T10:00:00Z"),
            tool("k2", "is running b…", "2026-12-14T10:00:05Z"),
            ChatMessage("turn:t1", Author.Notice, TURN_FAILED, at = "2026-12-14T10:00:09Z"),
        ))[0] as WorkLog
        assertEquals(listOf(StepState.Done, StepState.Failed), log.steps.map { it.state })
        assertEquals("Worked for 9s", workTitle(log, Instant.EPOCH))
    }

    @Test fun `without times, or under a second, the fold says no number`() {
        val log = feedRows(listOf(tool("k1", "is reading a…", ""))).single() as WorkLog
        assertEquals("Worked", workTitle(log, Instant.EPOCH))
    }

    @Test fun `Burooj's next message doesn't end the work`() {
        val rows = feedRows(listOf(tool("k1", "is a…", "2026-12-14T10:00:00Z"), ChatMessage("u2", Author.Burooj, "later", at = "2026-12-14T15:00:00Z")))
        assertEquals("Worked", workTitle(rows[0] as WorkLog, Instant.EPOCH))
    }

    @Test fun `durations read as T3 Code's do`() {
        assertEquals("850ms", formatDuration(850))
        assertEquals("4.2s", formatDuration(4_200))
        assertEquals("4s", formatDuration(4_000))
        assertEquals("42s", formatDuration(42_000))
        assertEquals("1m 0s", formatDuration(59_600))
        assertEquals("1h 2m 3s", formatDuration(3_723_000))
        assertEquals("2h", formatDuration(7_200_000))
    }

    @Test fun `a step reads on its own, keeping its ellipsis only while it runs`() {
        assertEquals("Running kubectl get pods", stepTitle(WorkStep("k", "is running kubectl get pods…", StepState.Done, null)))
        assertEquals("Running ls…", stepTitle(WorkStep("k", "is running ls…", StepState.Running, null)))
    }

    @Test fun `the activity row says what the bot is doing, and waiting on Burooj wins`() {
        assertNull(activityOf(listOf(you), working = false, botName = "Otto"))
        assertEquals(Activity(BotPresence.Thinking, "Otto is thinking…"), activityOf(listOf(you), working = true, botName = "Otto"))
        val running = tool("k1", "is running ls…", "", running = true)
        assertEquals(Activity(BotPresence.Working, "Otto is running ls…"), activityOf(listOf(you, running), working = true, botName = "Otto"))
        val reply = ChatMessage("r", Author.Bot, "Hi", streaming = true)
        assertEquals(BotPresence.Replying, activityOf(listOf(you, reply), working = false, botName = "Otto")!!.mood)
        val ask = ChatMessage("a", Author.Bot, "ok?", kind = MessageKind.Approval, card = Card(listOf(CardChoice("once", "Allow Once"))))
        assertEquals(Activity(BotPresence.Waiting, "Waiting for your approval"), activityOf(listOf(you, running, ask), working = true, botName = "Otto"))
        val answered = ask.copy(card = ask.card!!.copy(state = CardState.Answered, answer = "once"))
        assertEquals(BotPresence.Thinking, activityOf(listOf(you, answered), working = true, botName = "Otto")!!.mood)
    }
}
