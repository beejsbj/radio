package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-221, criterion 3: what Burooj types in a notification's reply box lands in that bot's
 * conversation, through the outbox, so the background worker (T-228) sends it with Radio closed.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class InlineReplyTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "inline-reply-test.db"), clock = { "2026-12-13T10:00:00.000Z" })

    private class CountingScheduler : OutboxScheduler {
        var scheduled = 0
        override fun schedule() { scheduled++ }
    }

    private val scheduler = CountingScheduler()

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), scheduler))
        runBlocking { store.saveBots(listOf(Bot("otto", "Otto", null, null, null, true))) }
    }

    @After fun tearDown() = RadioGraph.install(null)

    /** The broadcast the system sends when Burooj presses send in the box. */
    private fun replyIntent(botId: String?, text: String?): Intent {
        val intent = Intent(context, ReplyReceiver::class.java)
        if (botId != null) intent.putExtra(MainActivity.EXTRA_BOT, botId)
        if (text != null) {
            val box = RemoteInput.Builder(ReplyNotifier.KEY_REPLY).build()
            RemoteInput.addResultsToIntent(arrayOf(box), intent, Bundle().apply { putCharSequence(ReplyNotifier.KEY_REPLY, text) })
        }
        return intent
    }

    private fun messages() = runBlocking { store.conversation("otto").first().messages }

    @Test fun `the reply typed in the box is read from the notification's intent`() {
        assertEquals(InlineReply("otto", "On my way"), InlineReply.from(replyIntent("otto", "  On my way ")))
        assertNull("a box left empty", InlineReply.from(replyIntent("otto", "   ")))
        assertNull("no box at all", InlineReply.from(replyIntent("otto", null)))
        assertNull("no bot", InlineReply.from(replyIntent(null, "hello")))
    }

    @Test fun `a reply from the notification goes into the bot's conversation and is handed to the worker`() {
        runBlocking { deliverInlineReply(context, InlineReply("otto", "Yes, go ahead")) }

        val sent = messages().single { it.text == "Yes, go ahead" }
        assertEquals("waiting in the outbox like any message Burooj sends", Delivery.Sending, sent.delivery)
        assertEquals("the system is asked to deliver it, with Radio closed", 1, scheduler.scheduled)
        assertEquals(listOf("otto"), runBlocking { store.botsWithPending() })
    }

    @Test fun `each reply gets its own client message id, which is handed back to be logged`() {
        val first = runBlocking { deliverInlineReply(context, InlineReply("otto", "One")) }
        val second = runBlocking { deliverInlineReply(context, InlineReply("otto", "Two")) }

        assertTrue(first.startsWith("c_"))
        assertTrue("two replies are two messages, never one retried", first != second)
        val queued = messages().filter { it.text == "One" || it.text == "Two" }
        assertEquals(setOf(first, second), queued.map { it.id }.toSet())
    }

    @Test fun `the notification shows what was answered, so it does not look ignored`() {
        runBlocking { deliverInlineReply(context, InlineReply("otto", "Yes, go ahead")) }

        val manager = context.getSystemService(NotificationManager::class.java)
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(manager.activeNotifications.single().notification)!!
        assertEquals("Yes, go ahead", style.messages.last().text.toString())
    }

    @Test fun `the receiver queues the reply Radio was given`() {
        ReplyReceiver().onReceive(context, replyIntent("otto", "From the receiver"))

        // The receiver works off the main thread; wait for it.
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && messages().none { it.text == "From the receiver" }) Thread.sleep(50)
        assertTrue(messages().any { it.text == "From the receiver" })
    }
}
