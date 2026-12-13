package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * T-221 review fixes, at the door the ntfy app knocks on: an address without keys is not used, a
 * push that did not decrypt is not believed, and a drop reaches the backend through a job.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class RadioPushServiceTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "push-service-test.db"), clock = { "2026-12-13T10:00:00.000Z" })
    private val settings = PushSettings(context)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val service = Robolectric.buildService(RadioPushService::class.java).create().get()
    private val address = "https://ntfy.burooj.dev/upAbCdEfGh123456?up=1"

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        runBlocking { store.saveBots(listOf(Bot("otto", "Otto", null, null, null, true))) }
        settings.dropEndpoint()
        settings.removalDone()
        settings.registrationProblem = null
    }

    @After fun tearDown() = RadioGraph.install(null)

    private val reply = """{"v":0,"kind":"reply","bot":"otto","message_id":"m_1","text":"All done."}""".toByteArray()

    private fun jobs() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(PushRegistrationWork.UNIQUE_NAME).get()

    @Test fun `an address with its keys is kept and registered`() {
        service.onNewEndpoint(PushEndpoint(address, PublicKeySet("pub1", "auth1"), false), "default")

        assertEquals(address, settings.endpoint)
        assertEquals("pub1", settings.p256dh)
        assertEquals("auth1", settings.auth)
        assertTrue(settings.registrationOwed)
        assertEquals(1, jobs().size)
    }

    @Test fun `an address with no keys is refused, because replies must never go in the clear`() {
        service.onNewEndpoint(PushEndpoint(address, null, false), "default")

        assertNull(settings.endpoint)
        assertTrue(settings.registrationProblem!!.contains("encryption"))
        assertTrue("nothing is registered", jobs().isEmpty())
    }

    @Test fun `a push that decrypted is shown, and one that did not is not`() {
        service.onMessage(PushMessage(reply, false), "default")
        assertTrue(manager.activeNotifications.isEmpty())

        service.onMessage(PushMessage(reply, true), "default")
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun `when ntfy drops Radio the address is forgotten at once and the backend is told by a job`() {
        settings.saveEndpoint(address, "pub1", "auth1")

        service.onUnregistered("default")

        assertNull(settings.endpoint)
        assertTrue(settings.unregisterOwed)
        assertNotNull("a job, not a coroutine that dies with the service", jobs().singleOrNull())
    }

    @Test fun `a new address resets what the backend is owed`() {
        service.onNewEndpoint(PushEndpoint(address, PublicKeySet("pub1", "auth1"), false), "default")
        settings.markRegistered(address, "pub1", "auth1")
        assertFalse(settings.registrationOwed)

        service.onNewEndpoint(PushEndpoint(address + "x", PublicKeySet("pub2", "auth2"), false), "default")

        assertTrue(settings.registrationOwed)
    }

    @Test fun `the setup screen is told when the address arrives, with nobody pressing anything`() {
        var told = 0
        val listener = settings.watch { told++ }

        service.onNewEndpoint(PushEndpoint(address, PublicKeySet("pub1", "auth1"), false), "default")
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue("the screen was told", told > 0)
        settings.stopWatching(listener)
    }
}
