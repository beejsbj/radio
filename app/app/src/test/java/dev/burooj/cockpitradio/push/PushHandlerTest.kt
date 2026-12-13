package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import kotlinx.coroutines.runBlocking
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** T-221: what Radio does when the push service hands it something, with Radio closed or open. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class PushHandlerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "push-handler-test.db"), clock = { "2026-12-13T10:00:00.000Z" })
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        runBlocking { store.saveBots(listOf(Bot("otto", "Otto", null, "hsl(184 68% 58%)", null, true))) }
        VisibleConversation.botId = null
        // Constraints are never met here, so scheduled jobs only wait, where the test can count them.
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
    }

    @After fun tearDown() {
        RadioGraph.install(null)
        VisibleConversation.botId = null
    }

    private fun push(bot: String = "otto", text: String = "All done.") =
        """{"v":0,"kind":"reply","bot":"$bot","message_id":"m_1","text":"$text"}""".toByteArray()

    @Test fun `a reply pushed while Radio is closed becomes a notification from that bot`() {
        val shown = PushHandler.handle(context, push())

        assertTrue(shown)
        val notification = manager.activeNotifications.single().notification
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals("Otto", style.conversationTitle)
        assertEquals("All done.", style.messages.single().text)
    }

    @Test fun `a reply for the conversation Burooj is looking at needs no notification`() {
        VisibleConversation.botId = "otto"

        assertFalse(PushHandler.handle(context, push()))
        assertTrue(manager.activeNotifications.isEmpty())

        // Another bot's reply still does.
        assertTrue(PushHandler.handle(context, push(bot = "rose")))
    }

    @Test fun `a push that did not decrypt is never believed`() {
        assertFalse("sent in the clear, or encrypted to some other key", PushHandler.handle(context, push(), decrypted = false))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun followUps() = androidx.work.WorkManager.getInstance(context).getWorkInfosByTag(PushFollowUpWorker::class.java.name).get()

    @Test fun `a bot whose picture is not on the phone gets it fetched by a job that outlives the push`() {
        runBlocking { store.saveBots(listOf(Bot("otto", "Otto", null, "hsl(184 68% 58%)", "/cockpit/v0/bots/otto/face", true))) }

        PushHandler.handle(context, push())

        assertEquals("one job, handed to WorkManager rather than left in a coroutine", 1, followUps().size)
    }

    @Test fun `a reply cut short for the push is shown at once, and its rest is fetched`() {
        val cut = """{"v":0,"kind":"reply","bot":"otto","message_id":"m_9","text":"The start of a long answer…","truncated":true}""".toByteArray()

        assertTrue(PushHandler.handle(context, cut))

        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(manager.activeNotifications.single().notification)!!
        assertEquals("The start of a long answer…", style.messages.single().text)
        assertEquals(1, followUps().size)
    }

    @Test fun `a whole reply from a bot with no picture to fetch asks for nothing more`() {
        PushHandler.handle(context, push())

        assertTrue(followUps().isEmpty())
    }

    @Test fun `a push that is not a reply shows nothing`() {
        assertFalse(PushHandler.handle(context, """{"v":0,"kind":"approval","bot":"otto","message_id":"m_1","text":"Run?"}""".toByteArray()))
        assertFalse(PushHandler.handle(context, "garbage".toByteArray()))
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
