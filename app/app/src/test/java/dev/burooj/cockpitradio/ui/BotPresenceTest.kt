package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.BotSummary
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.face.FAILED_SHOW_MS
import dev.burooj.cockpitradio.ui.face.HOLD_MS
import dev.burooj.cockpitradio.ui.face.holdStep
import dev.burooj.cockpitradio.ui.face.wakeAt
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a bot's face shows (T-269), from the live stream and the stored conversation, and how long it holds. */
class BotPresenceTest {
    private val online = SyncStatus(connected = true)
    private val asked = ChatMessage("m1", Author.Burooj, "what's on today?")
    private val choices = listOf(CardChoice("once", "Allow once"), CardChoice("deny", "Deny"))

    /** T-288, criterion 6: "The last turn didn't finish" was cut to "The last turn didn't fin…" in the top bar at 1×. */
    @Test fun `a failed turn says it in a few words, and keeps the long form for a screen reader`() {
        assertEquals("Last turn failed", BotPresence.Failed.label)
        assertEquals("Last turn failed", conversationStatus(Bot("otto", "Otto", null, null, null, true), BotPresence.Failed, online).first)
        assertEquals("The last turn didn't finish", BotPresence.Failed.spoken)
        // Every other presence is spoken as it is written.
        BotPresence.entries.filter { it != BotPresence.Failed }.forEach { assertEquals(it.label, it.spoken) }
    }

    @Test fun `a quiet bot on a live stream is ready`() {
        assertEquals(BotPresence.Idle, presenceOf(online, listOf(asked, ChatMessage("m2", Author.Bot, "Two meetings."))))
    }

    @Test fun `a running turn with nothing showing yet is thinking`() {
        assertEquals(BotPresence.Thinking, presenceOf(online.copy(working = true), listOf(asked)))
    }

    @Test fun `a running tool is working, and a reply being written is replying`() {
        val tool = ChatMessage("t1", Author.Bot, "reading the calendar", streaming = true, kind = MessageKind.Tool)
        assertEquals(BotPresence.Working, presenceOf(online.copy(working = true), listOf(asked, tool)))
        val reply = ChatMessage("m2", Author.Bot, "Two meet", streaming = true)
        assertEquals(BotPresence.Replying, presenceOf(online.copy(working = true), listOf(asked, tool.copy(streaming = false), reply)))
    }

    @Test fun `an open approval waits for Burooj, even offline, and an answered one doesn't`() {
        val approval = ChatMessage("a1", Author.Bot, "Run ls?", kind = MessageKind.Approval, card = Card(choices))
        assertEquals(BotPresence.Waiting, presenceOf(SyncStatus(connected = false), listOf(asked, approval)))
        val answered = approval.copy(card = Card(choices, state = CardState.Answered, answer = "once"))
        assertEquals(BotPresence.Idle, presenceOf(online, listOf(asked, answered)))
    }

    @Test fun `a stream that can't connect is offline, one still opening is not, and a turn that ended in a notice failed`() {
        assertEquals(BotPresence.Offline, presenceOf(SyncStatus(connected = false, problem = "No signal"), listOf(asked)))
        assertEquals(BotPresence.Idle, presenceOf(SyncStatus(connected = false), listOf(asked)))
        val notice = ChatMessage("turn:t1", Author.Notice, "The turn failed.")
        assertEquals(BotPresence.Failed, presenceOf(online, listOf(asked, notice)))
    }

    @Test fun `a presence holds its beat, so a flicker of work never shows, but waiting shows at once`() {
        val idle = holdStep(holdStep(null, BotPresence.Thinking, now = 0), BotPresence.Idle, now = HOLD_MS + 1)
        val working = holdStep(idle, BotPresence.Working, now = HOLD_MS + 100)
        assertEquals(BotPresence.Idle, working.shown)
        assertEquals(BotPresence.Working, holdStep(working, BotPresence.Working, now = 2 * HOLD_MS + 2).shown)
        assertEquals(BotPresence.Waiting, holdStep(idle, BotPresence.Waiting, now = HOLD_MS + 100).shown)
    }

    @Test fun `the first presence a face shows is not held, so a newly opened conversation corrects at once`() {
        val first = holdStep(null, BotPresence.Thinking, now = 0)
        assertEquals(BotPresence.Idle, holdStep(first, BotPresence.Idle, now = 1).shown)
    }

    @Test fun `the hold says when it next needs looking at, so a clock step can't leave a stale state`() {
        val first = holdStep(null, BotPresence.Thinking, now = 0)
        val working = holdStep(first, BotPresence.Working, now = 10)
        // Still locked on Working; Idle is wanted: look again when the lock ends, and nothing is left after that.
        val held = holdStep(working, BotPresence.Idle, now = 20)
        assertEquals(BotPresence.Working, held.shown)
        assertEquals(working.lockedUntil, held.wakeAt(BotPresence.Idle))
        assertEquals(null, holdStep(held, BotPresence.Idle, now = held.lockedUntil).wakeAt(BotPresence.Idle))
    }

    @Test fun `only a turn that failed, was cut off or was refused shows the alert, not Burooj discarding his own message`() {
        val failed = ChatMessage("turn:t1", Author.Notice, "The turn failed.")
        val cutOff = ChatMessage("restart:e2", Author.Notice, "The backend restarted, so this reply was cut off.")
        val discarded = ChatMessage("discarded:c1", Author.Notice, "A message that couldn't be sent was discarded.")
        assertEquals(BotPresence.Failed, presenceOf(online, listOf(asked, failed)))
        assertEquals(BotPresence.Failed, presenceOf(online, listOf(asked, cutOff)))
        assertEquals(BotPresence.Idle, presenceOf(online, listOf(asked, discarded)))
        val refused = ChatMessage("a1", Author.Bot, "Run ls?", kind = MessageKind.Approval, card = Card(choices, state = CardState.Refused))
        assertEquals(BotPresence.Failed, presenceOf(online, listOf(asked, refused)))
    }

    @Test fun `the alert shows for a few seconds, then settles, and comes back only for a new presence`() {
        val alert = holdStep(null, BotPresence.Failed, now = 0)
        assertEquals(BotPresence.Failed, holdStep(alert, BotPresence.Failed, now = FAILED_SHOW_MS - 1).shown)
        assertEquals(FAILED_SHOW_MS, alert.wakeAt(BotPresence.Failed))
        val settled = holdStep(alert, BotPresence.Failed, now = FAILED_SHOW_MS)
        assertEquals(BotPresence.Idle, settled.shown)
        assertEquals(BotPresence.Idle, holdStep(settled, BotPresence.Failed, now = FAILED_SHOW_MS + 60_000).shown)
        assertEquals(null, settled.wakeAt(BotPresence.Failed))
        assertEquals(BotPresence.Thinking, holdStep(settled, BotPresence.Thinking, now = FAILED_SHOW_MS + 1).shown)
    }

    @Test fun `a second failure shows its alert even with only ready between the two`() {
        // A card answer refused, answered again, and refused again (the Opus review of #1, finding A).
        val settled = holdStep(holdStep(null, BotPresence.Failed, now = 0), BotPresence.Failed, now = FAILED_SHOW_MS)
        val ready = holdStep(settled, BotPresence.Idle, now = FAILED_SHOW_MS + 1_000)
        assertEquals(BotPresence.Idle, ready.shown)
        assertEquals(BotPresence.Failed, holdStep(ready, BotPresence.Failed, now = FAILED_SHOW_MS + 2_000).shown)
    }

    @Test fun `on the bot list, a bot is ready, needs you, or drains to offline with the list`() {
        val quiet = BotSummary(lastLine = "Two meetings.", lastFromBurooj = false, lastAt = null, unread = 0, needsYou = false)
        assertEquals(BotPresence.Idle, rowPresence(quiet, offline = false))
        assertEquals(BotPresence.Offline, rowPresence(quiet, offline = true))
        // A card that waits on Burooj still says so offline: it's waiting on him, not the bot.
        assertEquals(BotPresence.Waiting, rowPresence(quiet.copy(needsYou = true), offline = true))
    }
}
