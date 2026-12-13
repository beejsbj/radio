package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * T-222, criterion 1: what the bot does becomes items in the phone's copy of the conversation. The
 * events come from the fixtures the plugin's tests record (contract/fixtures/v0/stream-*.json), so a
 * change in what the plugin sends shows up here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationItemsTest {
    @get:Rule val folder = TemporaryFolder()

    private class Phone(scope: TestScope, file: File, val backend: FakeBackend) {
        val db = JdbcSqlDatabase(file)
        val store = ConversationStore(db, UnconfinedTestDispatcher(scope.testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val sync = ConversationSync(backend, store)
        val runner = OutboxRunner(Outbox(store, backend))

        suspend fun messages(bot: String = "otto") = store.conversation(bot).first().messages
        suspend fun item(id: String) = messages().single { it.id == id }
    }

    private fun TestScope.phone(backend: FakeBackend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)) =
        Phone(this, File(folder.root, "radio.db"), backend)

    /** A recorded stream fixture, event by event. */
    private fun recorded(name: String): List<ConversationEvent> =
        Json.parseToJsonElement(Fixtures.read(name)).jsonArray.map { ContractCodec.decodeEvent(it.toString()) }

    @Test fun `tool start and finish become one working line naming what the tool does`() = runTest {
        val phone = phone()
        val (started, started2, finished) = recorded("stream-tool-line.json").let { Triple(it[0], it[1], it[2]) }
        phone.store.apply(started) // turn.started
        phone.store.apply(started2) // tool.started

        val running = phone.messages().filter { it.kind == MessageKind.Tool }
        assertEquals(1, running.size)
        assertEquals("is running touch /tmp/cockpit-t222…", running.single().text)
        assertTrue("a running tool is still working", running.single().streaming)

        phone.store.apply(finished) // tool.completed
        phone.store.apply(finished) // a replay changes nothing

        val done = phone.messages().filter { it.kind == MessageKind.Tool }
        assertEquals("start and finish are one line, not two", 1, done.size)
        assertEquals(running.single().id, done.single().id)
        assertTrue("a finished tool has stopped working", !done.single().streaming)
    }

    @Test fun `a turn that ends closes a tool line the bot never finished`() = runTest {
        val phone = phone()
        recorded("stream-tool-line.json").take(2).forEach { phone.store.apply(it) }
        phone.store.apply(ConversationEvent.TurnCompleted(99, "otto", "t_0000000000000001", "success", "2026-12-13T00:00:01.000Z"))

        assertTrue(phone.messages().single { it.kind == MessageKind.Tool }.let { !it.streaming })
    }

    @Test fun `an approval request becomes a card offering the bot's choices`() = runTest {
        val phone = phone()
        val (turn, requested) = recorded("stream-approval.json")
        phone.store.apply(turn)
        phone.store.apply(requested)

        val card = phone.item("a_0000000000000001")
        assertEquals(MessageKind.Approval, card.kind)
        assertEquals(Author.Bot, card.author)
        assertTrue(card.text.contains("rm -r /tmp/cockpit-t222"))
        val c = card.card!!
        assertEquals(CardState.Open, c.state)
        assertNull(c.answer)
        assertEquals("rm -r /tmp/cockpit-t222", c.command)
        assertEquals(listOf("once", "session", "always", "deny"), c.choices.map { it.choice })
        assertEquals(listOf("Allow Once", "Allow Session", "Always Allow", "Deny"), c.choices.map { it.label })
    }

    @Test fun `a tap on the card sends the approval through the outbox, once, even across lost signal`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.approvalRequested("otto", "a1", "rm -r /tmp/cockpit-t222")
        advanceTimeBy(1_000)
        assertEquals(CardState.Open, phone.item("a1").card!!.state)

        // The tap happens with no signal: the card shows it as sending, and nothing reaches the bot yet.
        backend.reachable = false
        phone.store.answer("otto", "a1", "once")
        phone.runner.kick()
        advanceTimeBy(5_000)
        assertEquals(CardState.Sending, phone.item("a1").card!!.state)
        assertEquals("once", phone.item("a1").card!!.answer)
        assertTrue(backend.answers.isEmpty())

        // Signal returns, and the answer's reply is lost on the way back: the retry must not hurt.
        backend.reachable = true
        backend.dropNextResponse = true
        advanceTimeBy(60_000)

        assertEquals(listOf(Triple("otto", "a1", "once")), backend.answers)
        val answered = phone.item("a1").card!!
        assertEquals(CardState.Answered, answered.state)
        assertEquals("once", answered.answer)
    }

    @Test fun `a second tap on a card already answered sends nothing`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
        advanceTimeBy(1_000)

        phone.store.answer("otto", "a1", "deny")
        phone.store.answer("otto", "a1", "once") // a late second tap on the same card
        phone.runner.kick()
        advanceTimeBy(5_000)

        assertEquals(listOf(Triple("otto", "a1", "deny")), backend.answers)
        assertEquals("deny", phone.item("a1").card!!.answer)
    }

    @Test fun `a card that expired before the tap arrived says so instead of retrying for ever`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.runner.run() }
        // The card reached the phone; the bot's wait then timed out while the phone was away.
        backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
        phone.store.apply(ConversationEvent.ApprovalRequested(
            1, "otto", "a1", "t1", "Run this?", "rm -r /tmp/x", "", listOf(dev.burooj.cockpitradio.backend.CardChoice("once", "Allow once")),
            "2026-12-13T09:00:00.000Z",
        ))
        backend.approvalExpired("otto", "a1")

        phone.store.answer("otto", "a1", "once")
        phone.runner.kick()
        advanceTimeBy(60_000)

        assertTrue(backend.answers.isEmpty())
        assertEquals(CardState.Closed, phone.item("a1").card!!.state)
    }

    @Test fun `an approval that expires closes its card`() = runTest {
        val phone = phone()
        val (_, requested) = recorded("stream-approval.json")
        phone.store.apply(requested)
        phone.store.apply(ConversationEvent.ApprovalResolved(9, "otto", "a_0000000000000001", null, "expired", "2026-12-13T00:05:00.000Z"))

        assertEquals(CardState.Closed, phone.item("a_0000000000000001").card!!.state)
    }

    @Test fun `a question becomes a card with its choices unanswered`() = runTest {
        val phone = phone()
        val events = recorded("stream-question.json")
        phone.store.apply(events[0]) // turn.started
        phone.store.apply(events[1]) // question.asked

        val asked = events[1] as ConversationEvent.QuestionAsked
        val card = phone.item(asked.questionId)
        assertEquals(MessageKind.Question, card.kind)
        assertEquals("Which shift should I log today?", card.text)
        assertEquals(listOf("Afternoon 12-5", "Evening 5-9", "Full day"), card.card!!.choices.map { it.label })
        assertEquals(CardState.Open, card.card!!.state)
        assertNull("no choice is picked until Burooj taps one", card.card!!.answer)

        phone.store.apply(events[2]) // question.answered (by a tap)
        assertEquals(CardState.Answered, phone.item(asked.questionId).card!!.state)
        assertEquals("Evening 5-9", phone.item(asked.questionId).card!!.answer)
    }

    @Test fun `a voice turn is kept as one, from the stream or a history page`() = runTest {
        val phone = phone()
        phone.store.apply(ConversationEvent.UserMessage(1, "otto", "v1", "v1", "what time is it", "2026-12-13T09:00:00.000Z", kind = "voice_turn"))
        phone.store.apply(HistoryPage("otto", listOf(
            HistoryMessage(5, "v2", true, "and tomorrow?", true, "2026-12-13T09:01:00.000Z", kind = "voice_turn"),
            HistoryMessage(6, "c3", true, "typed", true, "2026-12-13T09:02:00.000Z"),
        ), null))

        val kinds = phone.messages().associate { it.id to it.kind }
        assertEquals(MessageKind.VoiceTurn, kinds["v1"])
        assertEquals(MessageKind.VoiceTurn, kinds["v2"])
        assertEquals(MessageKind.Text, kinds["c3"])
    }

    @Test fun `kind comes through the codec on the stream and on history pages, and a missing kind is text`() = runTest {
        val voice = ContractCodec.decodeEvent(
            """{"v":0,"seq":1,"type":"message.user","bot":"otto","at":"2026-12-13T09:00:00.000Z",""" +
                """"data":{"message_id":"v1","client_message_id":"v1","text":"what time is it","kind":"voice_turn"}}""",
        )
        // A stream from before T-211, and a history page from before T-232, carry no kind.
        val typed = ContractCodec.decodeEvent(
            """{"v":0,"seq":2,"type":"message.user","bot":"otto","at":"2026-12-13T09:00:01.000Z",""" +
                """"data":{"message_id":"t1","client_message_id":"t1","text":"typed"}}""",
        )
        val page = ContractCodec.decodeHistory(
            """{"bot":"otto","next_before":null,"messages":[""" +
                """{"position":5,"message_id":"v2","role":"user","text":"and tomorrow?","complete":true,"created_at":"2026-12-13T09:01:00.000Z","kind":"voice_turn"},""" +
                """{"position":6,"message_id":"t2","role":"user","text":"typed too","complete":true,"created_at":"2026-12-13T09:02:00.000Z"}]}""",
        )
        assertEquals("voice_turn", (voice as ConversationEvent.UserMessage).kind)
        assertEquals("text", (typed as ConversationEvent.UserMessage).kind)
        assertEquals(listOf("voice_turn", "text"), page.messages.map { it.kind })

        val phone = phone()
        phone.store.apply(voice)
        phone.store.apply(typed)
        phone.store.apply(page)
        assertEquals(
            mapOf("v1" to MessageKind.VoiceTurn, "t1" to MessageKind.Text, "v2" to MessageKind.VoiceTurn, "t2" to MessageKind.Text),
            phone.messages().associate { it.id to it.kind },
        )
    }

    @Test fun `cards and tool lines keep their place among the messages after a restart of the app`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val first = phone(backend)
        recorded("stream-approval.json").forEach { first.store.apply(it) }
        // Both fixtures count seq from 1; later in the same stream these come after the approval's.
        first.store.apply(ConversationEvent.ToolStarted(10, "otto", "tool_1", "t2", "is running ls…", "2026-12-13T00:00:01.000Z"))
        first.store.apply(ConversationEvent.ToolCompleted(11, "otto", "tool_1", "t2", "2026-12-13T00:00:02.000Z"))
        first.db.close()

        val reopened = phone(backend)
        val items: List<ChatMessage> = reopened.messages()
        assertEquals(listOf(MessageKind.Approval, MessageKind.Tool), items.map { it.kind })
        assertEquals(CardState.Answered, items.first().card!!.state)
    }

    // T-222 review --------------------------------------------------------------------------------

    @Test fun `a tap Hermes Agent refuses says so, and the card waits for an answer given elsewhere`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
        backend.refuseAnswers("a1") // the gate doesn't take this card's answer from Radio
        advanceTimeBy(1_000)

        phone.store.answer("otto", "a1", "once")
        phone.runner.kick()
        advanceTimeBy(60_000)

        assertTrue("the run never got the answer", backend.answers.isEmpty())
        val refused = phone.item("a1").card!!
        assertEquals("refused, not closed or expired: the run is still waiting", CardState.Refused, refused.state)
        assertEquals("once", refused.answer)
        assertNull("a refusal is not retried", phone.store.nextPendingAnswer("otto"))

        // Burooj answers it in Telegram: the card says it was answered there, not with Radio's tap.
        backend.approvalAnsweredElsewhere("otto", "a1")
        advanceTimeBy(1_000)
        val answered = phone.item("a1").card!!
        assertEquals(CardState.Answered, answered.state)
        assertNull(answered.answer)
    }

    @Test fun `a card answered elsewhere while a tap is on its way doesn't claim the tap`() = runTest {
        val phone = phone()
        phone.store.apply(ConversationEvent.ApprovalRequested(
            1, "otto", "a1", "t1", "Run this?", "rm -r /tmp/x", "", listOf(dev.burooj.cockpitradio.backend.CardChoice("once", "Allow once")),
            "2026-12-13T09:00:00.000Z",
        ))
        phone.store.answer("otto", "a1", "once") // sending, not yet taken
        phone.store.apply(ConversationEvent.ApprovalResolved(2, "otto", "a1", null, "answered", "2026-12-13T09:00:01.000Z"))

        val card = phone.item("a1").card!!
        assertEquals(CardState.Answered, card.state)
        assertNull("the tap never landed, so the card doesn't say it was the answer", card.answer)

        // A tap the run did take keeps its answer when the stream's own word comes later without one.
        phone.store.apply(ConversationEvent.ApprovalRequested(
            3, "otto", "a2", "t1", "Run this too?", "rm -r /tmp/y", "", listOf(dev.burooj.cockpitradio.backend.CardChoice("once", "Allow once")),
            "2026-12-13T09:00:02.000Z",
        ))
        phone.store.answer("otto", "a2", "once")
        phone.store.markAnswerSent("otto", "a2")
        phone.store.apply(ConversationEvent.ApprovalResolved(4, "otto", "a2", null, "answered", "2026-12-13T09:00:03.000Z"))
        assertEquals("once", phone.item("a2").card!!.answer)
    }

    @Test fun `a multi-select question takes several choices and sends them as one answer through the outbox`() = runTest {
        // The card and its answer as the plugin sends them.
        val (asked, answered) = recorded("stream-question-multi.json")
        asked as ConversationEvent.QuestionAsked
        answered as ConversationEvent.QuestionAnswered
        assertTrue(asked.multiSelect)
        assertEquals(listOf("eu-west", "ap-south"), answered.answers)
        assertEquals("""{"answers":["eu-west","ap-south"]}""", ContractCodec.encodeQuestionAnswers(listOf("eu-west", "ap-south")))

        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.questionAsked("otto", asked.questionId, asked.text, asked.choices, multiSelect = true)
        advanceTimeBy(1_000)
        val open = phone.item(asked.questionId).card!!
        assertTrue(open.multiSelect)
        assertEquals(emptyList<String>(), open.answers)

        phone.store.answerChoices("otto", asked.questionId, listOf("eu-west", "ap-south"))
        val sending = phone.item(asked.questionId).card!!
        assertEquals(CardState.Sending, sending.state)
        assertEquals(listOf("eu-west", "ap-south"), sending.answers)
        phone.runner.kick()
        advanceTimeBy(5_000)

        // The run got both choices in one answer, as Hermes Agent's clarify tool reads them.
        assertEquals(listOf(Triple("otto", asked.questionId, """["eu-west","ap-south"]""")), backend.answers)
        val done = phone.item(asked.questionId).card!!
        assertEquals(CardState.Answered, done.state)
        assertEquals(listOf("eu-west", "ap-south"), done.answers)
        assertEquals("eu-west, ap-south", done.answer)

        // The recorded stream alone gives the same card, as on a phone that missed the tap.
        val other = Phone(this, File(folder.root, "other-phone.db"), FakeBackend.fromFixtures(withRecordedStream = false))
        other.store.apply(asked)
        other.store.apply(answered)
        assertEquals(listOf("eu-west", "ap-south"), other.item(asked.questionId).card!!.answers)
    }

    @Test fun `a card belongs to its bot - a tap from another bot's conversation changes nothing`() = runTest {
        val phone = phone()
        phone.store.apply(ConversationEvent.ApprovalRequested(
            1, "rose", "a9", "t1", "Run this?", "rm -r /tmp/x", "", listOf(dev.burooj.cockpitradio.backend.CardChoice("once", "Allow once")),
            "2026-12-13T09:00:00.000Z",
        ))
        assertTrue("Rose's card isn't in Otto's conversation", phone.messages("otto").none { it.id == "a9" })

        phone.store.answer("otto", "a9", "once")
        phone.store.answerChoices("otto", "a9", listOf("once"))

        assertEquals(CardState.Open, phone.messages("rose").single { it.id == "a9" }.card!!.state)
        assertNull(phone.store.nextPendingAnswer("otto"))
        assertNull(phone.store.nextPendingAnswer("rose"))
    }

    @Test fun `a question's answer goes through the outbox once, and a second tap sends nothing`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.questionAsked("otto", "q1", "Which shift?", listOf("Afternoon", "Evening"))
        advanceTimeBy(1_000)

        phone.store.answer("otto", "q1", "Evening")
        phone.store.answer("otto", "q1", "Afternoon") // a late second tap
        phone.store.answerChoices("otto", "q1", listOf("Afternoon")) // not a multi-select question
        phone.runner.kick()
        advanceTimeBy(5_000)

        assertEquals(listOf(Triple("otto", "q1", "Evening")), backend.answers)
        val card = phone.item("q1").card!!
        assertEquals(CardState.Answered, card.state)
        assertEquals("Evening", card.answer)
    }

    @Test fun `a refused card that later expires closed without an answer`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
        backend.refuseAnswers("a1")
        advanceTimeBy(1_000)
        phone.store.answer("otto", "a1", "once")
        phone.runner.kick()
        advanceTimeBy(5_000)
        assertEquals(CardState.Refused, phone.item("a1").card!!.state)

        backend.approvalExpired("otto", "a1")
        advanceTimeBy(1_000)

        val card = phone.item("a1").card!!
        assertEquals(CardState.Closed, card.state)
        assertNull("Radio's tap was never taken, so it wasn't a late answer either", card.answer)
    }

    @Test fun `a refused card that a backend restart closes is closed without an answer`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        backgroundScope.launch { phone.runner.run() }
        advanceTimeBy(1_000)
        backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
        backend.refuseAnswers("a1")
        advanceTimeBy(1_000)
        phone.store.answer("otto", "a1", "once")
        phone.runner.kick()
        advanceTimeBy(5_000)
        assertEquals(CardState.Refused, phone.item("a1").card!!.state)

        backend.restart("epoch-2")
        advanceTimeBy(3_000)

        val card = phone.item("a1").card!!
        assertEquals(CardState.Closed, card.state)
        assertNull("Radio's tap was never taken, so it wasn't a late answer either", card.answer)
    }
}
