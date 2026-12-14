package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * The conversation store, its sync and its outbox, against the fake backend (which keeps contract
 * v0 using fixtures recorded from the plugin's tests) and a real SQLite file. Each test stands in
 * for something Burooj or the bot could observe: what the screen shows from the store, and what
 * the bot actually received.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val past = listOf("first question", "first answer", "second question", "second answer")

    /** One run of the app: a store on the phone's database file, with its sync and outbox. */
    private class Phone(scope: TestScope, file: File, val backend: Backend, pageSize: Int = 50) {
        val db = JdbcSqlDatabase(file)
        val store = ConversationStore(db, UnconfinedTestDispatcher(scope.testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val sync = ConversationSync(backend, store, pageSize)
        val outbox = Outbox(store, backend)
        val runner = OutboxRunner(outbox)
        fun close() = db.close()

        suspend fun messages(bot: String = "otto") = store.conversation(bot).first().messages
    }

    private fun backend() = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)

    private fun TestScope.phone(backend: Backend, pageSize: Int = 50) =
        Phone(this, File(folder.root, "radio.db"), backend, pageSize)

    // Criterion 1: it opens from the phone's copy ------------------------------------------------

    @Test fun `a conversation opens from the phone's copy while the backend is unreachable`() = runTest {
        val backend = backend()
        val first = phone(backend)
        first.sync.catchUp("otto") // signal: the newest page lands in the phone's database
        first.close()

        // Later: a fresh start of the app, in airplane mode.
        backend.reachable = false
        val reopened = phone(backend)
        val callsBeforeOpening = backend.requests

        val opened = reopened.messages()

        assertEquals(past, opened.map { it.text })
        assertEquals(listOf(Author.Burooj, Author.Bot, Author.Burooj, Author.Bot), opened.map { it.author })
        assertEquals("opening asks the backend for nothing", callsBeforeOpening, backend.requests)

        // Following the conversation while unreachable keeps the copy and says what's wrong.
        backgroundScope.launch { reopened.sync.follow("otto") }
        advanceTimeBy(5_000)
        assertEquals(past, reopened.messages().map { it.text })
        assertFalse(reopened.sync.status.value.connected)
        assertNotNull(reopened.sync.status.value.problem)
    }

    @Test fun `the bot list is kept on the phone, so the first screen opens offline too`() = runTest {
        val backend = backend()
        val first = phone(backend)
        first.store.saveBots(backend.listBots())
        first.close()

        backend.reachable = false
        val bots = phone(backend).store.bots()

        assertEquals(listOf("cook", "hermes", "otto", "rose"), bots.map { it.id })
        assertTrue(bots.single { it.id == "otto" }.isDefault)
        assertEquals("hsl(184 68% 58%)", bots.single { it.id == "otto" }.color)
    }

    // Criterion 2: an offline send is delivered once ---------------------------------------------

    @Test fun `a message sent offline shows as pending and is delivered exactly once when signal returns`() = runTest {
        val backend = backend()
        backend.reachable = false
        val phone = phone(backend)
        backgroundScope.launch { phone.runner.run() }

        phone.store.queueSend("otto", "buy cat food", "c9")
        phone.runner.kick()
        advanceTimeBy(20_000)

        val offline = phone.messages().single { it.id == "c9" }
        assertEquals("buy cat food", offline.text)
        assertEquals(Delivery.Sending, offline.delivery)
        assertTrue("nothing reached the bot yet", backend.delivered.isEmpty())

        backend.reachable = true
        advanceTimeBy(40_000)

        assertEquals(listOf("buy cat food"), backend.delivered.map { it.text })
        assertEquals(Delivery.Sent, phone.messages().single { it.id == "c9" }.delivery)

        // The stream's echo, a history page and a long quiet wait change nothing.
        phone.sync.catchUp("otto")
        advanceTimeBy(300_000)
        assertEquals(listOf("buy cat food"), backend.delivered.map { it.text })
        assertEquals(1, phone.messages().count { it.text == "buy cat food" })
    }

    @Test fun `a send whose answer was lost on the way back is not delivered twice`() = runTest {
        val backend = backend()
        backend.dropNextResponse = true
        val phone = phone(backend)
        backgroundScope.launch { phone.runner.run() }

        phone.store.queueSend("otto", "buy cat food", "c9")
        phone.runner.kick()
        advanceTimeBy(30_000)

        assertEquals("the bot has it once, though the phone never heard", listOf("buy cat food"), backend.delivered.map { it.text })
        assertEquals(Delivery.Sent, phone.messages().single { it.id == "c9" }.delivery)
    }

    @Test fun `a queued message survives the app being closed and is delivered after the next start`() = runTest {
        val backend = backend()
        backend.reachable = false
        val before = phone(backend)
        before.store.queueSend("otto", "buy cat food", "c9")
        before.close()

        backend.reachable = true
        val after = phone(backend)
        assertEquals(Delivery.Sending, after.messages().single { it.id == "c9" }.delivery)
        backgroundScope.launch { after.runner.run() }
        after.runner.kick()
        advanceTimeBy(5_000)

        assertEquals(listOf("buy cat food"), backend.delivered.map { it.text })
        assertEquals(Delivery.Sent, after.messages().single { it.id == "c9" }.delivery)
    }

    @Test fun `a message the backend can never accept is marked not sent and does not block the next`() = runTest {
        val backend = backend()
        backend.failNextSend = BackendException.Http(413, "too long")
        val phone = phone(backend)
        backgroundScope.launch { phone.runner.run() }

        phone.store.queueSend("otto", "a very long message", "c1")
        phone.store.queueSend("otto", "a short one", "c2")
        phone.runner.kick()
        advanceTimeBy(5_000)

        assertEquals(listOf("a short one"), backend.delivered.map { it.text })
        val byId = phone.messages().associateBy { it.id }
        assertEquals(Delivery.Failed, byId.getValue("c1").delivery)
        assertEquals(Delivery.Sent, byId.getValue("c2").delivery)

        // Burooj can try the failed one again.
        phone.store.retry("otto", "c1")
        phone.runner.kick()
        advanceTimeBy(5_000)
        assertEquals(listOf("a short one", "a very long message"), backend.delivered.map { it.text })
    }

    @Test fun `messages are delivered in the order they were sent`() = runTest {
        val backend = backend()
        backend.reachable = false
        val phone = phone(backend)
        backgroundScope.launch { phone.runner.run() }
        listOf("one", "two", "three").forEachIndexed { i, text -> phone.store.queueSend("otto", text, "c$i") }
        phone.runner.kick()
        advanceTimeBy(10_000)
        backend.reachable = true
        advanceTimeBy(40_000)

        assertEquals(listOf("one", "two", "three"), backend.delivered.map { it.text })
        // Pending messages sit after everything the backend has, in the order sent.
        assertEquals(listOf("one", "two", "three"), phone.messages().takeLast(3).map { it.text })
    }

    // Criterion 3: merging doesn't duplicate ------------------------------------------------------

    @Test fun `live deltas and a later history page merge without duplicates`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()

        // Live: Burooj's message echoes and the bot's reply streams in.
        backend.userEcho("otto", "c7", "what's on today?")
        backend.botSays("otto", "m7", "You have", complete = false)
        backend.botSays("otto", "m7", "You have two things", complete = false)
        runCurrent()
        val streaming = phone.messages().last()
        assertEquals("You have two things", streaming.text)
        assertTrue(streaming.streaming)

        backend.botSays("otto", "m7", "You have two things today.", complete = true)
        runCurrent()

        // Later a history page arrives that covers the same messages (and the older ones).
        phone.sync.catchUp("otto")
        advanceUntilIdle()

        val messages = phone.messages()
        assertEquals(past + listOf("what's on today?", "You have two things today."), messages.map { it.text })
        assertEquals(messages.size, messages.map { it.id }.distinct().size)
        assertFalse(messages.last().streaming)
        assertEquals(Delivery.Sent, messages.single { it.id == "c7" }.delivery)
    }

    @Test fun `a stale history page never undoes a message the stream already completed`() = runTest {
        val phone = phone(backend())
        phone.store.apply(
            dev.burooj.cockpitradio.backend.ConversationEvent.BotText(1, "otto", "m7", "t1", "Final answer.", complete = true, at = "2026-12-13T09:00:00.002Z"),
        )

        phone.store.apply(HistoryPage("otto", listOf(HistoryMessage(9, "m7", false, "Fin", complete = false, createdAt = "2026-12-13T09:00:00.002Z")), null))

        val message = phone.messages().single()
        assertEquals("Final answer.", message.text)
        assertFalse(message.streaming)
    }

    @Test fun `replaying the stream after a reconnect changes nothing`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()
        backend.userEcho("otto", "c7", "hello")
        backend.botSays("otto", "m7", "Hi", complete = false)
        backend.botSays("otto", "m7", "Hi there", complete = true)
        runCurrent()
        val once = phone.messages()

        backend.dropConnection() // the phone reconnects and the backend replays everything it holds
        advanceTimeBy(3_000)

        assertEquals(once, phone.messages())
    }

    @Test fun `older pages slot in before the newest ones, in order, even when every message has the same time`() = runTest {
        val phone = phone(backend(), pageSize = 3)
        phone.sync.catchUp("otto") // the newest three
        assertEquals(past.drop(1), phone.messages().map { it.text })
        assertTrue(phone.store.conversation("otto").first().hasOlder)

        assertTrue(phone.sync.loadOlder("otto"))

        assertEquals(past, phone.messages().map { it.text })
        assertFalse(phone.store.conversation("otto").first().hasOlder)
        assertFalse(phone.sync.loadOlder("otto"))
    }

    @Test fun `catching up after a long absence fills the gap without touching what is already stored`() = runTest {
        val backend = backend()
        val phone = phone(backend, pageSize = 2)
        phone.sync.catchUp("otto")
        val known = phone.messages().map { it.text }

        // While the phone is away, five more messages land (more than one page).
        (1..5).forEach { backend.botSays("otto", "n$it", "news $it") }
        phone.sync.catchUp("otto")

        assertEquals(known + (1..5).map { "news $it" }, phone.messages().map { it.text })
    }

    // PR #4 review fixes ---------------------------------------------------------------------------

    /** Burooj reads Otto's answer, asks again, and (as the screen does when he leaves and returns) the sync is restarted mid-reply. */
    private suspend fun TestScope.reopenedMidReply(backend: FakeBackend, phone: Phone) {
        val first: Job = backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()
        backend.userEcho("otto", "rv-c1", "hi")
        backend.botSays("otto", "rv-m1", "Hello.", complete = true, turnId = "t0")
        backend.turnCompleted("otto", "t0")
        backend.userEcho("otto", "rv-c2", "what's on today?")
        backend.botSays("otto", "rv-m2", "You have", complete = false, turnId = "t1")
        runCurrent()
        first.cancel() // he leaves the screen…
        backgroundScope.launch { phone.sync.follow("otto") } // …and comes back while Otto is still answering
        advanceTimeBy(3_000)
        runCurrent()
    }

    @Test fun `a reply half streamed when the conversation is reopened is finished by the rest of it`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        reopenedMidReply(backend, phone)
        assertEquals("the reply is still streaming after the reopen", true, phone.messages().last().streaming)

        backend.botSays("otto", "rv-m2", "You have two things today.", complete = true, turnId = "t1")
        runCurrent()
        phone.sync.catchUp("otto")
        advanceUntilIdle()

        val reply = phone.messages().last()
        assertEquals("You have two things today.", reply.text)
        assertFalse(reply.streaming)
    }

    @Test fun `a turn ending finishes only that turn's messages`() = runTest {
        val phone = phone(backend())
        phone.store.apply(ConversationEvent.BotText(1, "otto", "m1", "t0", "Hel", complete = false, at = "2026-12-13T09:00:00.001Z"))
        phone.store.apply(ConversationEvent.BotText(2, "otto", "m2", "t1", "You have", complete = false, at = "2026-12-13T09:00:00.002Z"))

        phone.store.apply(ConversationEvent.TurnCompleted(3, "otto", "t0", "success", "2026-12-13T09:00:00.003Z"))

        val byId = phone.messages().associateBy { it.id }
        assertFalse("the finished turn's message is closed", byId.getValue("m1").streaming)
        assertTrue("another turn's message is still being written", byId.getValue("m2").streaming)
    }

    @Test fun `an event older than the stream cursor is not applied again, so it cannot resurrect a deleted message`() = runTest {
        val phone = phone(backend())
        phone.store.apply(ConversationEvent.BotText(1, "otto", "m1", "t1", "Working on it", complete = false, at = "2026-12-13T09:00:00.001Z"))
        phone.store.apply(ConversationEvent.MessageDeleted(2, "otto", "m1", "2026-12-13T09:00:00.002Z"))

        // A replay (after a reconnect that asked from too early) brings the first event again.
        phone.store.apply(ConversationEvent.BotText(1, "otto", "m1", "t1", "Working on it", complete = false, at = "2026-12-13T09:00:00.001Z"))

        assertEquals(emptyList<String>(), phone.messages().map { it.text })
    }

    @Test fun `a message finished early is corrected by a later history page holding the whole text`() = runTest {
        val phone = phone(backend())
        phone.store.apply(ConversationEvent.BotText(1, "otto", "m2", "t1", "You have", complete = false, at = "2026-12-13T09:00:00.001Z"))
        phone.store.apply(ConversationEvent.TurnCompleted(2, "otto", "t1", "success", "2026-12-13T09:00:00.002Z"))
        assertEquals("You have", phone.messages().single().text) // closed at the partial text

        phone.store.apply(HistoryPage("otto", listOf(HistoryMessage(9, "m2", false, "You have two things today.", complete = true, createdAt = "2026-12-13T09:00:00.001Z")), null))

        val message = phone.messages().single()
        assertEquals("You have two things today.", message.text)
        assertFalse(message.streaming)
    }

    @Test fun `a message finished early is corrected by its own message completed event`() = runTest {
        val phone = phone(backend())
        phone.store.apply(ConversationEvent.BotText(1, "otto", "m2", "t1", "You have", complete = false, at = "2026-12-13T09:00:00.001Z"))
        phone.store.apply(ConversationEvent.TurnCompleted(2, "otto", "t1", "success", "2026-12-13T09:00:00.002Z"))

        phone.store.apply(ConversationEvent.BotText(3, "otto", "m2", "t1", "You have two things today.", complete = true, at = "2026-12-13T09:00:00.003Z"))

        assertEquals("You have two things today.", phone.messages().single().text)
    }

    @Test fun `a reconnect resumes from the last event seen, not from the start`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()
        backend.userEcho("otto", "c7", "hello")
        backend.botSays("otto", "m7", "Hi there", complete = true)
        runCurrent()

        backend.dropConnection()
        advanceTimeBy(3_000)

        assertEquals("it connected again", 2, backend.streamRequests.size)
        assertEquals(StreamCursor("fixture", 102), backend.streamRequests.last())
    }

    @Test fun `after the app restarts the stream resumes from where the last run stopped`() = runTest {
        val backend = backend()
        val before = phone(backend)
        val run = backgroundScope.launch { before.sync.follow("otto") }
        runCurrent()
        backend.userEcho("otto", "c7", "hello")
        backend.botSays("otto", "m7", "Hi there", complete = true)
        runCurrent()
        run.cancel()
        before.close()

        val after = phone(backend)
        backgroundScope.launch { after.sync.follow("otto") }
        runCurrent()

        assertEquals(StreamCursor("fixture", 102), backend.streamRequests.last())
        assertEquals(listOf("hello", "Hi there"), after.messages().takeLast(2).map { it.text })
    }

    @Test fun `a backend restart ends the reply in progress and says it was cut off`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()
        backend.userEcho("otto", "c7", "what's on today?")
        backend.turnStarted("otto", "t1", "c7")
        backend.botSays("otto", "m7", "You have", complete = false)
        runCurrent()
        assertTrue(phone.sync.status.value.working)

        backend.restart("epoch-2")
        advanceTimeBy(3_000)

        val messages = phone.messages()
        assertFalse("the reply stays as far as it got, no longer growing", messages.single { it.id == "m7" }.streaming)
        assertEquals("You have", messages.single { it.id == "m7" }.text)
        assertEquals(1, messages.count { it.author == Author.Notice })
        assertTrue(messages.last { it.author == Author.Notice }.text.contains("restarted"))
        assertFalse(phone.sync.status.value.working)
        assertEquals(StreamCursor("epoch-2", 0), phone.store.streamCursor("otto"))
    }

    @Test fun `a failed or cancelled turn is shown plainly, once, even when its event is replayed`() = runTest {
        val phone = phone(backend())
        for ((outcome, word) in listOf("failure" to "failed", "cancelled" to "cancelled")) {
            val event = ConversationEvent.TurnCompleted(0, "otto", "turn-$outcome", outcome, "2026-12-13T09:00:00.004Z")
            phone.store.apply(event)
            phone.store.apply(event)
            val notices = phone.messages().filter { it.author == Author.Notice }
            assertTrue("a notice saying $word", notices.any { it.text.contains(word) })
        }
        assertEquals(2, phone.messages().count { it.author == Author.Notice })
        phone.store.apply(ConversationEvent.TurnCompleted(0, "otto", "turn-ok", "success", "2026-12-13T09:00:00.005Z"))
        assertEquals(2, phone.messages().count { it.author == Author.Notice })
    }

    @Test fun `a quiet bot shows as connected as soon as its stream opens`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("rose") }
        runCurrent()

        assertTrue(phone.sync.status.value.connected)
        assertEquals(null, phone.sync.status.value.problem)
    }

    @Test fun `after a backend restart with nothing to replay, the stream still shows as connected`() = runTest {
        val backend = backend()
        val phone = phone(backend)
        backgroundScope.launch { phone.sync.follow("otto") }
        runCurrent()
        backend.botSays("otto", "m1", "Hi")
        runCurrent()

        backend.restart("epoch-2") // its replay buffer is empty now
        advanceTimeBy(3_000)

        assertTrue(phone.sync.status.value.connected)
        assertEquals(null, phone.sync.status.value.problem)
    }

    @Test fun `a response that breaks apart does not stop the outbox`() = runTest {
        for (failure in listOf<Throwable>(IOException("connection reset reading the body"), IllegalArgumentException("not JSON"))) {
            val fake = backend()
            var broken = true
            val flaky = object : Backend by fake {
                override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt {
                    if (broken) {
                        broken = false
                        throw failure
                    }
                    return fake.sendText(botId, text, clientMessageId)
                }
            }
            val phone = Phone(this, File(folder.root, "radio-${failure::class.simpleName}.db"), flaky)
            val runner = backgroundScope.launch { phone.runner.run() }
            phone.store.queueSend("otto", "buy cat food", "c9")
            phone.runner.kick()

            advanceTimeBy(5_000)

            assertTrue("the outbox is still running after $failure", runner.isActive)
            assertEquals(listOf("buy cat food"), fake.delivered.map { it.text })
            assertEquals(Delivery.Sent, phone.messages().single { it.id == "c9" }.delivery)
            runner.cancel()
        }
    }

    @Test fun `catching up after an absence longer than any page limit leaves no hole`() = runTest {
        val backend = backend()
        val phone = phone(backend, pageSize = 2)
        phone.sync.catchUp("otto")
        val known = phone.messages().map { it.text }

        // 60 new messages: thirty pages of two, more than one catch-up used to be willing to walk.
        (1..60).forEach { backend.botSays("otto", "n$it", "news $it") }
        phone.sync.catchUp("otto")

        assertEquals(known + (1..60).map { "news $it" }, phone.messages().map { it.text })
    }

    @Test fun `a partial reply that first arrives in a history page has no streaming cursor in its text`() = runTest {
        val phone = phone(backend())

        phone.store.apply(HistoryPage("otto", listOf(HistoryMessage(9, "m2", false, "You have \u2589", complete = false, createdAt = "2026-12-13T09:00:00.001Z")), null))

        assertEquals("You have", phone.messages().single().text)
    }

    @Test fun `the database carries a schema version for the first migration to start from`() = runTest {
        val phone = phone(backend())

        // T-222's columns were that first migration (1 became 2); T-229's gap and log id made it 3; T-269's read marks, 4.
        assertEquals(4L, phone.db.query("PRAGMA user_version").single().values.single())
    }

    @Test fun `a version 1 database gains T-222's columns and keeps every message`() = runTest {
        val backend = backend()
        val first = phone(backend)
        first.sync.catchUp("otto")
        // Make it the database T-210 shipped: none of T-222's columns, version 1.
        listOf("kind", "card", "answer", "answer_state").forEach { first.db.execute("ALTER TABLE message DROP COLUMN $it") }
        first.db.execute("PRAGMA user_version = 1")
        first.close()

        val upgraded = phone(backend)

        assertEquals(4L, upgraded.db.query("PRAGMA user_version").single().values.single())
        assertEquals(past, upgraded.messages().map { it.text })
        assertTrue(upgraded.messages().all { it.kind == MessageKind.Text && it.card == null })
    }

    @Test fun `opening an upgraded database again changes nothing`() = runTest {
        val backend = backend()
        val first = phone(backend)
        first.sync.catchUp("otto")
        listOf("kind", "card", "answer", "answer_state").forEach { first.db.execute("ALTER TABLE message DROP COLUMN $it") }
        first.db.execute("PRAGMA user_version = 1")
        first.close()
        val upgraded = phone(backend)
        val columns = upgraded.db.query("PRAGMA table_info(message)").map { it["name"] }
        val rows = upgraded.db.query("SELECT * FROM message ORDER BY rowid")
        upgraded.close()

        // The second start finds version 4 and must not try to add the columns again.
        val again = phone(backend)

        assertEquals(4L, again.db.query("PRAGMA user_version").single().values.single())
        assertEquals(columns, again.db.query("PRAGMA table_info(message)").map { it["name"] })
        assertEquals(rows, again.db.query("SELECT * FROM message ORDER BY rowid"))
        assertEquals(past, again.messages().map { it.text })
    }

    @Test fun `a version 2 database gains T-229's gap and log id columns and keeps its sync progress`() = runTest {
        val backend = backend()
        val first = phone(backend, pageSize = 3)
        first.sync.catchUp("otto")
        val progress = first.store.syncState("otto")
        // Make it the database T-222 shipped: version 2, no gap or log id.
        listOf("gap_floor", "gap_cursor", "log_id").forEach { first.db.execute("ALTER TABLE sync_state DROP COLUMN $it") }
        first.db.execute("PRAGMA user_version = 2")
        first.close()

        val upgraded = phone(backend, pageSize = 3)

        assertEquals(4L, upgraded.db.query("PRAGMA user_version").single().values.single())
        // What was synced is kept (the log's id is not known until the next page names it), and no gap is invented.
        assertEquals(progress.copy(logId = null), upgraded.store.syncState("otto"))
        assertEquals(past.drop(1), upgraded.messages().map { it.text })
        assertTrue(upgraded.sync.loadOlder("otto"))
        assertEquals(past, upgraded.messages().map { it.text })
    }

    @Test fun `a 0_1_41 database keeps everything it holds, and nothing in it shows as unread`() = runTest {
        val backend = backend()
        val first = phone(backend)
        first.store.saveBots(backend.listBots())
        first.sync.catchUp("otto")
        first.store.markHeard("otto", "heard-1")
        first.store.queueSend("otto", "still on its way", "c_pending")
        first.db.execute(
            "INSERT INTO attachment (bot, message_id, idx, name, type, size, path) VALUES ('otto', 'c_pending', 0, 'a.txt', 'text/plain', 1, '/held/a.txt')",
        )
        val progress = first.store.syncState("otto")
        val tables = listOf("message", "attachment", "heard_reply", "bot", "sync_state")
        val before = tables.associateWith { first.db.query("SELECT * FROM $it ORDER BY rowid") }
        // Make it the database 0.1.41 shipped: version 3, and no read marks at all.
        first.db.execute("DROP TABLE read_mark")
        first.db.execute("PRAGMA user_version = 3")
        first.close()

        val upgraded = phone(backend)

        assertEquals(4L, upgraded.db.query("PRAGMA user_version").single().values.single())
        tables.forEach { assertEquals(it, before.getValue(it), upgraded.db.query("SELECT * FROM $it ORDER BY rowid")) }
        assertEquals(progress, upgraded.store.syncState("otto"))
        assertEquals("c_pending", upgraded.store.nextPending("otto")?.id)
        assertTrue(upgraded.store.isHeard("otto", "heard-1"))
        // Opened offline, before the bot list is fetched again: what was stored before the update is all read.
        val summaries = upgraded.store.summaries().first()
        assertTrue(summaries.isNotEmpty())
        assertTrue(summaries.values.all { it.unread == 0 })
        // And a reply after the update is new.
        upgraded.store.apply(
            HistoryPage("otto", listOf(HistoryMessage(1_000, "after-update", false, "fresh", complete = true, createdAt = "2030-01-01T00:00:00.000Z")), null),
        )
        assertEquals(1, upgraded.store.summaries().first().getValue("otto").unread)
    }
}
