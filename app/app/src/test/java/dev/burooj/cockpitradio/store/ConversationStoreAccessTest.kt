package dev.burooj.cockpitradio.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * How the store uses its database (T-229, from the PR #4 reviews): [SqlDatabase] is single-connection
 * and says callers serialise, so reads wait for each other and for writes, and the database is opened
 * on a worker thread, not on whichever thread built the store.
 */
class ConversationStoreAccessTest {
    /** Counts the threads inside the database at once. Each call lingers, so a second thread would be caught in it. */
    private class ProbeDatabase(private val inner: SqlDatabase) : SqlDatabase {
        private val threads = AtomicInteger()
        private val depth = ThreadLocal.withInitial { 0 }
        @Volatile var mostThreadsAtOnce = 0
            private set
        val calls = AtomicInteger()

        private fun <T> inside(body: () -> T): T {
            calls.incrementAndGet()
            if (depth.get() == 0) {
                val now = threads.incrementAndGet()
                synchronized(this) { mostThreadsAtOnce = maxOf(mostThreadsAtOnce, now) }
            }
            depth.set(depth.get() + 1)
            try {
                Thread.sleep(2)
                return body()
            } finally {
                depth.set(depth.get() - 1)
                if (depth.get() == 0) threads.decrementAndGet()
            }
        }

        override fun execute(sql: String, vararg args: Any?) = inside { inner.execute(sql, *args) }
        override fun query(sql: String, vararg args: Any?): List<Row> = inside { inner.query(sql, *args) }
        override fun <T> transaction(body: () -> T): T = inside { inner.transaction(body) }
        override fun close() = inner.close()
    }

    @Test fun `reads and writes from many threads never overlap inside the database`() = runBlocking {
        val probe = ProbeDatabase(JdbcSqlDatabase(null))
        val store = ConversationStore(probe, Dispatchers.IO)
        store.saveBots(listOf(dev.burooj.cockpitradio.backend.Bot("otto", "Otto", null, null, null, true)))
        store.queueSend("otto", "hello", "c_1")

        coroutineScope {
            (1..12).flatMap {
                listOf(
                    async(Dispatchers.Default) { store.conversation("otto").first() },
                    async(Dispatchers.Default) { store.syncState("otto") },
                    async(Dispatchers.Default) { store.bots() },
                    async(Dispatchers.Default) { store.nextPending("otto") },
                    async(Dispatchers.Default) { store.botsWithPending() },
                    async(Dispatchers.Default) { store.streamCursor("otto") },
                    async(Dispatchers.Default) { store.nextPendingAnswer("otto") },
                    async(Dispatchers.Default) { store.markSent("otto", "c_1") },
                )
            }.awaitAll()
        }

        assertTrue("the probe saw nothing", probe.calls.get() > 50)
        assertEquals("two threads were inside the database at once", 1, probe.mostThreadsAtOnce)
    }

    @Test fun `the database is opened on a worker thread, and only when first needed`() = runBlocking {
        val builder = Thread.currentThread()
        var openedOn: Thread? = null
        var opened = 0
        val store = ConversationStore.opening({
            opened++
            openedOn = Thread.currentThread()
            JdbcSqlDatabase(null)
        })

        assertEquals("building the store opened the database", 0, opened)
        assertNull(openedOn)

        assertTrue(store.bots().isEmpty())
        store.queueSend("otto", "hi", "c_1")
        store.conversation("otto").first()

        assertEquals("the database was opened more than once", 1, opened)
        assertNotSame("the database was opened on the thread that built the store", builder, openedOn)
    }

    /** A database whose writes take a while, so a caller can be waiting for the store while another holds it. */
    private class SlowWrites(private val inner: SqlDatabase) : SqlDatabase by inner {
        @Volatile var delayMs = 0L
        override fun <T> transaction(body: () -> T): T {
            Thread.sleep(delayMs)
            return inner.transaction(body)
        }
    }

    @Test fun `a push arriving while the main thread's own write is in flight does not freeze the main thread`() {
        // PushHandler runs on the main thread and blocks it with runBlocking(IO) { withTimeoutOrNull(3_000) { store.bots() } }.
        // The store's lock must be let go on the worker thread: if releasing it needs a hop back to the thread
        // that is blocked waiting for it, the wait only ends at the timeout (3 s, and no bot name for the notification).
        val main = Executors.newSingleThreadExecutor { Thread(it, "main-like") }
        val mainDispatcher = main.asCoroutineDispatcher()
        val slow = SlowWrites(JdbcSqlDatabase(null))
        val store = ConversationStore(slow, Dispatchers.IO)
        slow.delayMs = 400
        try {
            // A write started on the main thread, which then waits on the worker thread (the lock is held meanwhile).
            CoroutineScope(mainDispatcher).launch { store.queueSend("otto", "hi", "c_1") }
            val blocked = main.submit(Callable {
                Thread.sleep(100) // the write is now in flight on the worker
                val start = System.nanoTime()
                val bots = runBlocking(Dispatchers.IO) { withTimeoutOrNull(3_000) { store.bots() } }
                bots to (System.nanoTime() - start) / 1_000_000
            })

            val (bots, waitedMs) = blocked.get()

            assertNotNull("the read timed out after $waitedMs ms", bots)
            assertTrue("the main thread was blocked for $waitedMs ms", waitedMs < 1_500)
        } finally {
            mainDispatcher.close()
        }
    }
}
