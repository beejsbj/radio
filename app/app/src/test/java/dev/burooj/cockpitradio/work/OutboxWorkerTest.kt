package dev.burooj.cockpitradio.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.Row
import dev.burooj.cockpitradio.store.SqlDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T-228: what the background worker does with the queue, and how it is asked to run. The worker
 * runs the same [Outbox] the screen uses, from the process's [RadioGraph].
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class OutboxWorkerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    // Android's own SQLite under Robolectric, as on the phone (the JDBC driver is not visible inside Robolectric's class loader).
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "worker-test.db"), clock = { "2026-12-13T10:00:00.000Z" })

    @Before fun setUp() {
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), WorkManagerOutboxScheduler(context)))
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After fun tearDown() = RadioGraph.install(null)

    private fun runWorker(): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<OutboxWorker>(context).build().doWork()
    }

    private fun queued(botId: String = "otto") = runBlocking { store.conversation(botId).first().messages }

    @Test fun `with Radio closed, the worker delivers what was queued, in order`() {
        runBlocking {
            store.queueSend("otto", "first", "c_1")
            store.queueSend("otto", "second", "c_2")
        }

        val result = runWorker()

        assertEquals(ListenableWorker.Result.success(), result)
        assertNull(runBlocking { store.nextPending("otto") })
        assertEquals(listOf("first", "second"), runBlocking { backend.history("otto") }.messages.takeLast(2).map { it.text })
    }

    @Test fun `a network that can't reach the backend is a retry, never a failed message`() {
        runBlocking { store.queueSend("otto", "hello", "c_1") }
        backend.reachable = false // CONNECTED is satisfied (there is a network) but the tailnet route is down

        val result = runWorker()

        assertEquals(ListenableWorker.Result.retry(), result)
        val message = queued().single { it.text == "hello" }
        assertEquals("still waiting, not marked failed", Delivery.Sending, message.delivery)

        backend.reachable = true // the route is back; WorkManager runs it again after its backoff
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNull(runBlocking { store.nextPending("otto") })
        assertEquals("delivered once", 1, runBlocking { backend.history("otto") }.messages.count { it.text == "hello" })
    }

    @Test fun `a message the backend will never accept is marked not sent, and the worker is done`() {
        runBlocking { store.queueSend("otto", "hello", "c_1") }
        backend.failNextSend = BackendException.UnknownBot("otto")

        val result = runWorker()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(Delivery.Failed, queued().single { it.text == "hello" }.delivery)
    }

    @Test fun `the worker is expedited, so Doze does not hold a reply typed in a notification until a maintenance window`() {
        val spec = WorkManagerOutboxScheduler(context).request().workSpec

        assertTrue("expedited", spec.expedited)
        assertEquals("with no quota left it still runs, as ordinary work", OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals("linear backoff, so a long outage does not push the next try hours away", BackoffPolicy.LINEAR, spec.backoffPolicy)
        assertEquals(20_000L, spec.backoffDelayDuration)
    }

    @Test fun `a new send replaces the waiting pass, so it does not sit behind the old pass's backoff`() {
        val scheduler = WorkManagerOutboxScheduler(context)

        scheduler.schedule() // the first pass, waiting for a network
        val first = infos().single()
        scheduler.schedule() // a message queued later

        // REPLACE drops the old pass; only the new one is left, and nothing blocks it.
        val current = infos().single()
        assertTrue("a different pass from the first", current.id != first.id)
        assertEquals("not a blocked child waiting for the old pass's backoff", WorkInfo.State.ENQUEUED, current.state)
        assertEquals(NetworkType.CONNECTED, current.constraints.requiredNetworkType)
    }

    @Test fun `a pass that throws asks to be run again instead of ending the chain`() {
        val failing = FailingDatabase(AndroidSqlDatabase.open(context, "worker-fail-test.db"))
        val flaky = ConversationStore(failing, clock = { "2026-12-13T10:00:00.000Z" })
        RadioGraph.install(RadioGraph(flaky, backend, Outbox(flaky, backend), WorkManagerOutboxScheduler(context)))
        runBlocking { flaky.queueSend("otto", "hello", "c_1") }
        failing.failQueries = true

        assertEquals(ListenableWorker.Result.retry(), runWorker())

        failing.failQueries = false
        assertEquals("and the message is still there for the next pass", ListenableWorker.Result.success(), runWorker())
        assertEquals(1, runBlocking { backend.history("otto") }.messages.count { it.text == "hello" })
    }

    @Test fun `a key the backend refuses stops the retries and the message says why in plain words`() {
        runBlocking { store.queueSend("otto", "hello", "c_1") }
        backend.failNextSend = BackendException.Unauthorized()

        val result = runWorker()

        assertEquals("no retry on a backoff that would last all day", ListenableWorker.Result.success(), result)
        val message = queued().single { it.text == "hello" }
        assertEquals(Delivery.Failed, message.delivery)
        val problem = message.problem ?: ""
        assertTrue(problem, problem.contains("key"))
        assertTrue(problem.contains("revoked"))
        // Once the key is sorted out, trying again sends the same message.
        runBlocking { store.retry("otto", "c_1") }
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(1, runBlocking { backend.history("otto") }.messages.count { it.text == "hello" })
    }

    @Test fun `a phone with no key yet does not retry either`() {
        runBlocking { store.queueSend("otto", "hello", "c_1") }
        backend.failNextSend = BackendException.NoKey()

        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertEquals(Delivery.Failed, queued().single { it.text == "hello" }.delivery)
    }

    private fun infos() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkManagerOutboxScheduler.UNIQUE_NAME).get()

    /** A database that fails its queries when told to, as a full disk or a corrupt page would. */
    private class FailingDatabase(private val inner: SqlDatabase) : SqlDatabase by inner {
        @Volatile var failQueries = false
        override fun query(sql: String, vararg args: Any?): List<Row> {
            if (failQueries) throw IllegalStateException("database is locked")
            return inner.query(sql, *args)
        }
    }
}
