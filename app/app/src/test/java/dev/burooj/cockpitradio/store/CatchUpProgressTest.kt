package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HistoryPage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * T-229: catching up after a long absence on bad signal. A walk through history saves its progress
 * after every page, so a connection that dies part-way is resumed by the next one instead of
 * starting again from the newest page; and a history file that was made afresh (a new log id) is
 * synced from scratch instead of being mistaken for the old one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CatchUpProgressTest {
    @get:Rule val folder = TemporaryFolder()
    private var files = 0

    private val past = listOf("first question", "first answer", "second question", "second answer")

    /** The backend as the phone sees it on bad signal: history requests are counted, and fail once [budget] runs out. */
    private class Signal(private val inner: Backend) : Backend by inner {
        val asked = mutableListOf<Long?>()
        /** History requests still to be answered before signal is lost; null means all of them. */
        var budget: Int? = null
        /** Rewrites the page, for a backend that names no log. */
        var unnamed = false

        override suspend fun history(botId: String, before: Long?, limit: Int): HistoryPage {
            asked += before
            val left = budget
            if (left != null) {
                if (left <= 0) throw BackendException.Unreachable(IOException("signal lost"))
                budget = left - 1
            }
            val page = inner.history(botId, before, limit)
            return if (unnamed) page.copy(logId = null) else page
        }
    }

    private class Phone(scope: TestScope, val backend: FakeBackend, pageSize: Int, db: SqlDatabase) {
        val signal = Signal(backend)
        val store = ConversationStore(db, UnconfinedTestDispatcher(scope.testScheduler), clock = { "2026-12-13T10:00:00.000Z" })
        val sync = ConversationSync(signal, store, pageSize)

        suspend fun texts() = store.conversation("otto").first().messages.map { it.text }

        /** One connection: catches up, ending when signal is lost. True when it got all the way. */
        suspend fun connect(budget: Int?): Boolean {
            signal.budget = budget
            signal.asked.clear()
            return try {
                sync.catchUp("otto")
                true
            } catch (e: BackendException.Unreachable) {
                false
            } finally {
                signal.budget = null
            }
        }
    }

    private fun TestScope.phone(pageSize: Int = 2, db: SqlDatabase = JdbcSqlDatabase(null)): Phone {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        return Phone(this, backend, pageSize, db)
    }

    private fun FakeBackend.say(prefix: String, count: Int, from: Int = 1) =
        (from until from + count).forEach { botSays("otto", "$prefix$it", "$prefix $it") }

    private fun news(prefix: String, count: Int, from: Int = 1) = (from until from + count).map { "$prefix $it" }

    // Progress is saved per page ------------------------------------------------------------------

    @Test fun `a catch-up that loses signal after any page is resumed from there, not from the newest page`() = runTest {
        // How many pages a whole walk takes.
        val whole = phone().also { it.connect(null); it.backend.say("n", 40); it.connect(null) }
        val pages = whole.signal.asked.size
        assertTrue("the walk should take many pages, took $pages", pages > 15)

        for (pagesBeforeSignalLost in 0..pages) {
            val phone = phone()
            phone.connect(null) // the newest page; the phone holds the conversation's last two messages
            val held = phone.texts()
            phone.backend.say("n", 40)

            val finished = phone.connect(pagesBeforeSignalLost)
            val afterFailure = phone.store.syncState("otto")
            assertEquals("signal lost after $pagesBeforeSignalLost pages", pagesBeforeSignalLost >= pages, finished)
            if (pagesBeforeSignalLost in 1 until pages) {
                assertNotNull("a walk stopped after $pagesBeforeSignalLost pages left no gap cursor", afterFailure.gap)
            }

            assertTrue(phone.connect(null))

            assertEquals("after $pagesBeforeSignalLost pages", held + news("n", 40), phone.texts())
            // Resuming costs one look at the newest page, then only the pages not yet fetched.
            val expectedRequests = if (pagesBeforeSignalLost == 0) pages else 1 + pages - pagesBeforeSignalLost
            assertEquals("requests when resuming after $pagesBeforeSignalLost pages", expectedRequests, phone.signal.asked.size)
            assertNull(phone.store.syncState("otto").gap)
        }
    }

    @Test fun `when only a few requests get through each time, a long catch-up still finishes`() = runTest {
        val phone = phone()
        phone.connect(null)
        val held = phone.texts()
        phone.backend.say("n", 60)

        var connections = 0
        do {
            connections++
        } while (!phone.connect(budget = 3) && connections < 60)

        // 60 messages are 30 pages. Every connection must make progress: it can never take more of them than pages.
        assertTrue("took $connections connections", connections <= 30)
        assertEquals(held + news("n", 60), phone.texts())
    }

    @Test fun `an interruption at every page boundary, three times over, with messages arriving in between, leaves no hole`() = runTest {
        val reach = 0..7
        for (first in reach) for (second in reach) for (third in reach) {
            val phone = phone()
            phone.connect(null)
            val held = phone.texts()

            phone.backend.say("a", 10)
            phone.connect(first)
            phone.backend.say("b", 8)
            phone.connect(second)
            phone.backend.say("k", 6)
            phone.connect(third)
            assertTrue("$first/$second/$third", phone.connect(null))

            val expected = held + news("a", 10) + news("b", 8) + news("k", 6)
            assertEquals("interrupted after $first, $second and $third pages", expected, phone.texts())
            assertNull(phone.store.syncState("otto").gap)
            assertEquals(
                "the watermark is not the newest message",
                phone.backend.history("otto", null, 1).messages.last().position,
                phone.store.syncState("otto").watermark,
            )
        }
    }

    @Test fun `the progress survives the app being closed between two connections`() = runTest {
        val file = File(folder.root, "radio-${files++}.db")
        val first = phone(db = JdbcSqlDatabase(file))
        first.connect(null)
        val held = first.texts()
        first.backend.say("n", 30)
        assertFalse(first.connect(4))
        val stateBefore = first.store.syncState("otto")

        // A new process: the same file, a new store and sync.
        val second = Phone(this, first.backend, 2, JdbcSqlDatabase(file))
        assertEquals(stateBefore, second.store.syncState("otto"))
        assertTrue(second.connect(null))

        assertEquals(held + news("n", 30), second.texts())
        assertEquals("the second connection restarted from the newest page", 1 + 15 + 1 - 4, second.signal.asked.size)
    }

    @Test fun `a page and the progress that goes with it are stored together or not at all`() = runTest {
        class DropsProgress(private val inner: SqlDatabase) : SqlDatabase by inner {
            var failing = false
            override fun execute(sql: String, vararg args: Any?) {
                if (failing && sql.startsWith("UPDATE sync_state SET watermark")) throw IOException("the disk went away")
                inner.execute(sql, *args)
            }
        }
        val db = DropsProgress(JdbcSqlDatabase(null))
        val phone = phone(db = db)
        phone.connect(null)
        val held = phone.texts()
        phone.backend.say("n", 10)
        val before = phone.store.syncState("otto")

        db.failing = true
        try {
            phone.sync.catchUp("otto")
            error("the catch-up should have failed")
        } catch (e: IOException) {
            // the disk failed while saving the first page's progress
        }
        db.failing = false

        assertEquals("a page was stored without its progress", held, phone.texts())
        assertEquals(before, phone.store.syncState("otto"))
        assertTrue(phone.connect(null))
        assertEquals(held + news("n", 10), phone.texts())
    }

    @Test fun `older messages can be loaded while a gap waits, and the gap still fills afterwards`() = runTest {
        val phone = phone(pageSize = 3)
        phone.connect(null)
        phone.backend.say("n", 20)
        assertFalse(phone.connect(3)) // a gap now lies between the old and the new messages

        while (phone.sync.loadOlder("otto")) Unit
        assertTrue(phone.connect(null))

        assertEquals(past + news("n", 20), phone.texts())
        assertFalse(phone.store.conversation("otto").first().hasOlder)
    }

    // A history file made afresh ---------------------------------------------------------------------

    @Test fun `the log's id is kept with the sync progress`() = runTest {
        val phone = phone()
        phone.connect(null)

        assertEquals("testlog00000", phone.store.syncState("otto").logId)
    }

    @Test fun `when the backend's history file is made afresh, the new log is synced in full, not mistaken for the old`() = runTest {
        val phone = phone(pageSize = 3)
        phone.connect(null)
        val held = phone.texts() // the last three of the old log, at positions up to its watermark
        assertTrue("the old log should have a watermark above 3", phone.store.syncState("otto").watermark!! > 3)

        // history.db is deleted: numbering starts over at 1, with a new id. Eight messages arrive, so the new
        // log's positions climb past the old watermark; the first two (at or below it) were once wrongly assumed stored.
        phone.backend.recreateLog("log-b")
        phone.backend.say("n", 8)
        phone.connect(null)
        while (phone.sync.loadOlder("otto")) Unit

        assertEquals(held + news("n", 8), phone.texts())
        assertEquals("log-b", phone.store.syncState("otto").logId)
        assertNull(phone.store.syncState("otto").gap)
    }

    @Test fun `a page that names no log never resets what was synced`() = runTest {
        val phone = phone()
        phone.connect(null)
        val held = phone.texts()
        phone.backend.say("n", 10)
        phone.signal.unnamed = true

        assertFalse(phone.connect(2))
        assertTrue(phone.connect(null))

        assertEquals(held + news("n", 10), phone.texts())
        assertEquals("testlog00000", phone.store.syncState("otto").logId)
    }
}
