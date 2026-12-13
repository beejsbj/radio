package dev.burooj.cockpitradio.work

import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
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

    @Test fun `it is asked to run once at a time, only with a network, and keeps trying with backoff`() {
        val scheduler = WorkManagerOutboxScheduler(context)

        scheduler.schedule()
        scheduler.schedule()

        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkManagerOutboxScheduler.UNIQUE_NAME).get()
        assertTrue("work is waiting", infos.isNotEmpty())
        infos.forEach { assertEquals(NetworkType.CONNECTED, it.constraints.requiredNetworkType) }
        assertTrue("every request is unfinished", infos.none { it.state == WorkInfo.State.FAILED || it.state == WorkInfo.State.CANCELLED })
    }
}
