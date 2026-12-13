package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.core.app.NotificationCompat
import androidx.work.ListenableWorker
import androidx.work.workDataOf
import androidx.work.testing.TestListenableWorkerBuilder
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * T-221 review fixes: what a push could not carry (the bot's picture, the rest of a long reply)
 * reaches the notification afterwards, from a job that survives the service that handled the push.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
// The face is drawn and its pixels read, which needs the real graphics.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PushFollowUpWorkerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "push-follow-test.db"), clock = { "2026-12-13T10:00:00.000Z" })
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val otto = Bot("otto", "Otto", null, "hsl(184 68% 58%)", "/cockpit/v0/bots/otto/face", true)

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        runBlocking { store.saveBots(listOf(otto)) }
        PushSettings(context).quiet = false
        java.io.File(context.cacheDir, "faces").deleteRecursively()
        manager.cancelAll()
        VisibleConversation.botId = null
    }

    @After fun tearDown() = RadioGraph.install(null)

    private fun redPicture(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun run(vararg input: Pair<String, String>): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<PushFollowUpWorker>(context).setInputData(workDataOf(*input)).build().doWork()
    }

    private fun style(): NotificationCompat.MessagingStyle =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(manager.activeNotifications.single().notification)!!

    /** The colour of the bot's face on the first message of the notification, 20 px in from the edge (clear of the letter). */
    private fun faceColour(): Int {
        val icon = style().messages.first().person!!.icon!!.toIcon(context)
        return (icon.loadDrawable(context) as BitmapDrawable).bitmap.getPixel(20, 96)
    }

    private fun showFirstReply(text: String = "First.", id: String = "m_1", truncated: Boolean = false) {
        val faces = BotFaces(context)
        ReplyNotifier(context).showReply(PushPayload("otto", id, text, null, truncated), otto, faces.face("otto", otto))
    }

    @Test fun `the picture arrives after the notification and replaces the coloured letter on every message`() {
        showFirstReply("First.", "m_1")
        showFirstReply("Second.", "m_2")
        val letterColour = faceColour()
        backend.faces["otto"] = redPicture()

        assertEquals(ListenableWorker.Result.success(), run("bot" to "otto"))

        val notification = manager.activeNotifications.single().notification
        assertEquals("still one notification, still both messages", listOf("First.", "Second."), style().messages.map { it.text.toString() })
        assertNotEquals("the old face is gone from the earlier message", letterColour, faceColour())
        assertEquals("and the new one is the picture", android.graphics.Color.RED, faceColour())
        assertEquals(
            "every bot message has the new face",
            android.graphics.Color.RED,
            (style().messages.last().person!!.icon!!.toIcon(context).loadDrawable(context) as BitmapDrawable).bitmap.getPixel(20, 96),
        )
        assertTrue("a redraw never makes a sound", notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun `what Burooj said from the box stays as he said it when the face is redrawn`() {
        showFirstReply("Question?")
        ReplyNotifier(context).showSentReply("otto", "Otto", BotFaces(context).face("otto", otto), "My answer")
        backend.faces["otto"] = redPicture()

        run("bot" to "otto")

        assertEquals(listOf("Question?", "My answer"), style().messages.map { it.text.toString() })
        assertEquals("his own message still has no bot person", null, style().messages.last().person)
    }

    @Test fun `the rest of a reply cut short for the push replaces its beginning, in place`() {
        // (Android itself clips a notification's message to 1024 characters; the conversation has all of it.)
        val whole = "The whole of a long answer, " + "with many lines. ".repeat(40)
        backend.botSays("otto", "m_9", whole)
        showFirstReply("The whole of a long answer, with many…", "m_9", truncated = true)

        assertEquals(ListenableWorker.Result.success(), run("bot" to "otto", "message_id" to "m_9"))

        assertEquals(listOf(whole), style().messages.map { it.text.toString() })
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun `only the cut-short message is replaced, not an earlier one from the same bot`() {
        backend.botSays("otto", "m_2", "Full second.")
        showFirstReply("Earlier.", "m_1")
        showFirstReply("Full sec…", "m_2", truncated = true)

        run("bot" to "otto", "message_id" to "m_2")

        assertEquals(listOf("Earlier.", "Full second."), style().messages.map { it.text.toString() })
    }

    @Test fun `with the backend out of reach the fetch is tried again later and the notification is left as it is`() {
        backend.botSays("otto", "m_9", "Whole.")
        showFirstReply("Wh…", "m_9", truncated = true)
        backend.reachable = false

        assertEquals(ListenableWorker.Result.retry(), run("bot" to "otto", "message_id" to "m_9"))

        assertEquals(listOf("Wh…"), style().messages.map { it.text.toString() })
    }

    @Test fun `the face is drawn at once even when the rest of a long reply has to be asked for again`() {
        showFirstReply("Wh…", "m_9", truncated = true) // the full text is not in the backend's history yet
        backend.faces["otto"] = redPicture()

        assertEquals("the text is fetched again later", ListenableWorker.Result.retry(), run("bot" to "otto", "message_id" to "m_9"))

        assertEquals("but the face did not wait for it", android.graphics.Color.RED, faceColour())
        assertEquals(listOf("Wh…"), style().messages.map { it.text.toString() })
    }

    @Test fun `a job WorkManager cancels is cancelled, not retried as if the backend were down`() {
        showFirstReply("Wh…", "m_9", truncated = true)
        val cancelling = object : dev.burooj.cockpitradio.backend.Backend by backend {
            override suspend fun history(botId: String, before: Long?, limit: Int): dev.burooj.cockpitradio.backend.HistoryPage =
                throw kotlinx.coroutines.CancellationException("replaced by a newer job")
        }
        RadioGraph.install(RadioGraph(store, cancelling, Outbox(store, cancelling), OutboxScheduler.None))

        val thrown = runCatching { run("bot" to "otto", "message_id" to "m_9") }.exceptionOrNull()

        assertTrue("the cancellation propagates: $thrown", thrown is kotlinx.coroutines.CancellationException)
    }

    @Test fun `a notification that was dismissed is not brought back`() {
        backend.faces["otto"] = redPicture()

        assertEquals(ListenableWorker.Result.success(), run("bot" to "otto"))

        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun `with no bot named it only warms the picture cache for every bot`() {
        backend.faces["otto"] = redPicture()

        assertEquals(ListenableWorker.Result.success(), run())

        assertTrue(BotFaces(context).hasPicture("otto"))
    }
}
