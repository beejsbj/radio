package dev.burooj.cockpitradio.push

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T-221: telling the plugin where to publish this phone's replies, and with which keys to encrypt
 * them. A network is not the tailnet, so an unreachable backend is a retry; a refused address is
 * recorded for the setup screen; a drop by the ntfy app reaches the backend even when Radio is closed.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class PushRegistrationWorkerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "push-reg-test.db"), clock = { "2026-12-13T10:00:00.000Z" })
    private val settings = PushSettings(context)
    private val address = "https://ntfy.burooj.dev/upAbCdEfGh123456?up=1"
    private val other = "https://ntfy.burooj.dev/upZyXwVuTs654321?up=1"

    @Before fun setUp() {
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        settings.dropEndpoint()
        settings.removalDone()
        settings.registrationProblem = null
    }

    @After fun tearDown() = RadioGraph.install(null)

    private fun run(): ListenableWorker.Result = runBlocking { TestListenableWorkerBuilder<PushRegistrationWorker>(context).build().doWork() }

    @Test fun `the address and keys ntfy made are given to the backend and remembered as registered`() {
        settings.saveEndpoint(address, "pub1", "auth1")

        assertEquals(ListenableWorker.Result.success(), run())

        assertEquals(address, backend.pushEndpoint)
        assertEquals("the plugin is given the keys it must encrypt to", "pub1" to "auth1", backend.pushKeys)
        assertTrue(settings.registered)
        assertFalse(settings.registrationOwed)
    }

    @Test fun `with no tailnet route the registration waits and tries again`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        backend.reachable = false

        assertEquals(ListenableWorker.Result.retry(), run())
        assertNull(backend.pushEndpoint)
        assertTrue("still owed", settings.registrationOwed)

        backend.reachable = true
        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(address, backend.pushEndpoint)
    }

    @Test fun `an address the backend refuses is recorded for the setup screen, not retried`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        backend.failNextPush = BackendException.Http(400, "push endpoint must be on https://ntfy.burooj.dev")

        assertEquals(ListenableWorker.Result.failure(), run())

        assertTrue(settings.registrationProblem!!.contains("ntfy.burooj.dev"))
        assertNull(backend.pushEndpoint)
    }

    @Test fun `an address already registered is not sent again`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        settings.markRegistered(address, "pub1", "auth1")
        val before = backend.requests

        assertEquals(ListenableWorker.Result.success(), run())

        assertEquals(before, backend.requests)
    }

    @Test fun `a new address replaces the registered one, even though one was registered before`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        assertEquals(ListenableWorker.Result.success(), run())

        // The ntfy app made a new address (and new keys): the backend still has the old.
        settings.saveEndpoint(other, "pub2", "auth2")
        assertTrue(settings.registrationOwed)
        assertEquals(ListenableWorker.Result.success(), run())

        assertEquals(other, backend.pushEndpoint)
        assertEquals("pub2" to "auth2", backend.pushKeys)
    }

    @Test fun `new keys for the same address are registered too`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        assertEquals(ListenableWorker.Result.success(), run())

        settings.saveEndpoint(address, "pub2", "auth2")

        assertTrue("the backend would encrypt to a key the phone no longer has", settings.registrationOwed)
        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals("pub2" to "auth2", backend.pushKeys)
    }

    @Test fun `a new address that arrives while one is being registered is not marked registered by the old answer`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        // The ntfy app hands Radio a new address while the first registration is in flight.
        backend.duringRegisterPush = {
            backend.duringRegisterPush = null
            settings.saveEndpoint(other, "pub2", "auth2")
        }

        assertEquals("the newer address is still owed, so the work runs again", ListenableWorker.Result.retry(), run())
        assertFalse("the answer for the old address must not mark the new one registered", settings.registered)
        assertTrue(settings.registrationOwed)

        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(other, backend.pushEndpoint)
        assertTrue(settings.registered)
    }

    @Test fun `when ntfy drops Radio the backend is told, and keeps being told until it is`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        run()
        settings.dropEndpoint()
        assertTrue(settings.unregisterOwed)
        backend.reachable = false

        assertEquals(ListenableWorker.Result.retry(), run())
        assertTrue("still owed while the backend can't be reached", settings.unregisterOwed)
        assertEquals(address, backend.pushEndpoint)

        backend.reachable = true
        assertEquals(ListenableWorker.Result.success(), run())
        assertNull(backend.pushEndpoint)
        assertEquals(1, backend.unregistered)
        assertFalse(settings.unregisterOwed)
    }

    @Test fun `an address made after a drop is registered, not removed`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        run()
        settings.dropEndpoint()
        settings.saveEndpoint(other, "pub2", "auth2")

        assertEquals(ListenableWorker.Result.success(), run())

        assertEquals(other, backend.pushEndpoint)
        assertEquals(0, backend.unregistered)
    }

    @Test fun `each start of Radio owes the backend the address afresh`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        run()
        assertFalse(settings.registrationOwed)
        var asked = 0

        PushSetup.onAppStart(context, distributorChosen = true) { asked++ }

        assertEquals("the push service is asked for Radio's address again", 1, asked)
        assertTrue("owed again, in case the backend lost it", settings.registrationOwed)
        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals("the backend was told a second time", 2, backend.registrations)
    }

    @Test fun `a registration run that WorkManager cancels is cancelled, not retried as a backend problem`() {
        settings.saveEndpoint(address, "pub1", "auth1")
        backend.duringRegisterPush = { throw kotlinx.coroutines.CancellationException("replaced by a newer registration") }

        val thrown = runCatching { run() }.exceptionOrNull()

        assertTrue("the cancellation propagates: $thrown", thrown is kotlinx.coroutines.CancellationException)
    }

    @Test fun `a start with no push service chosen asks nobody and registers nothing`() {
        var asked = 0

        PushSetup.onAppStart(context, distributorChosen = false) { asked++ }

        assertEquals(0, asked)
        assertFalse(settings.registrationOwed)
    }

    @Test fun `it is asked to run only with a network`() {
        PushRegistrationWork.schedule(context)

        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(PushRegistrationWork.UNIQUE_NAME).get()
        assertTrue(infos.isNotEmpty())
        infos.forEach { assertEquals(NetworkType.CONNECTED, it.constraints.requiredNetworkType) }
        assertTrue(infos.none { it.state == WorkInfo.State.FAILED })
    }
}
