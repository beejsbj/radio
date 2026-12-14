package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.BotSummary
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.face.HOLD_MS
import dev.burooj.cockpitradio.ui.face.holdStep
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a bot's face shows (T-269), from the live stream and the stored conversation, and how long it holds. */
class BotPresenceTest {
    private val online = SyncStatus(connected = true)
    private val asked = ChatMessage("m1", Author.Burooj, "what's on today?")
    private val choices = listOf(CardChoice("once", "Allow once"), CardChoice("deny", "Deny"))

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
        val idle = holdStep(null, BotPresence.Idle, now = 0)
        val working = holdStep(idle, BotPresence.Working, now = 100)
        assertEquals(BotPresence.Idle, working.shown)
        assertEquals(BotPresence.Working, holdStep(working, BotPresence.Working, now = HOLD_MS + 1).shown)
        assertEquals(BotPresence.Waiting, holdStep(idle, BotPresence.Waiting, now = 100).shown)
    }

    @Test fun `on the bot list, a bot is ready, needs you, or drains to offline with the list`() {
        val quiet = BotSummary(lastLine = "Two meetings.", lastFromBurooj = false, lastAt = null, unread = 0, needsYou = false)
        assertEquals(BotPresence.Idle, rowPresence(quiet, offline = false))
        assertEquals(BotPresence.Offline, rowPresence(quiet, offline = true))
        // A card that waits on Burooj still says so offline: it's waiting on him, not the bot.
        assertEquals(BotPresence.Waiting, rowPresence(quiet.copy(needsYou = true), offline = true))
    }
}
