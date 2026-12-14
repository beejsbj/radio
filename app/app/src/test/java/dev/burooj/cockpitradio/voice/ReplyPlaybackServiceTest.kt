package dev.burooj.cockpitradio.voice

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** T-263: how the playback service stops, and what it says when it can't speak. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ReplyPlaybackServiceTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "playback-service-test.db"), clock = { "2026-12-14T10:00:00.000Z" })
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)

    /** Speaks at once, or, with [models] false, says the speech models aren't on the phone. */
    private class FakeVoice(private val listener: SpeechListener, private val models: Boolean) : ReplyVoice {
        val spoken = mutableListOf<String>()
        override suspend fun prepare(): Boolean {
            if (!models) listener.onNeedsDownload(150_000_000, mobile = true)
            return models
        }
        override fun speak(utteranceId: String, text: String, voice: String) {
            spoken += utteranceId
            listener.onFinished(utteranceId)
        }
        override fun stop() = Unit
        override fun release() = Unit
    }

    private var voice: FakeVoice? = null

    /** Speaks until [finish] is called for it, like a long reply. */
    private class HoldingVoice(private val listener: SpeechListener) : ReplyVoice {
        val spoken = mutableListOf<String>()
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) { spoken += utteranceId }
        fun finish(utteranceId: String) = listener.onFinished(utteranceId)
        override fun stop() = Unit
        override fun release() = Unit
    }

    private fun playerThat(models: Boolean) {
        ReplyPlaybackService.newPlayer = { _, scope, voiceFor, _, onIdle, onProblem ->
            ReplyPlayer(scope, { FakeVoice(it, models).also { v -> voice = v } }, voiceFor, onIdle, onProblem)
        }
    }

    @Before fun setUp() {
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        ReplyPlaybackService.callRunning = { false }
        ReplyPlaybackService.callStarted = { kotlinx.coroutines.flow.MutableStateFlow(false) }
    }

    @After fun tearDown() {
        RadioGraph.install(null)
        ReplyPlaybackService.callRunning = { dev.burooj.cockpitradio.calling.Calls.current.value != null }
        ReplyPlaybackService.newPlayer = { c, s, v, e, i, p -> ReplyPlayer.create(c, s, v, e, i, p) }
    }

    private fun service(botId: String, name: String, messageId: String): ServiceController<ReplyPlaybackService> =
        Robolectric.buildService(ReplyPlaybackService::class.java, ReplyPlaybackService.playIntent(context, botId, name, messageId, "Words of $messageId.")).create()

    private fun ServiceController<ReplyPlaybackService>.again(botId: String, name: String, messageId: String, startId: Int) {
        get().onStartCommand(ReplyPlaybackService.playIntent(context, botId, name, messageId, "Words of $messageId."), 0, startId)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `the service stops with the start id it last handled, so a start that arrives as it stops is not cut off`() {
        playerThat(models = true)
        val controller = service("otto", "Otto", "r1")
        controller.startCommand(0, 1)
        idle()
        val shadow = shadowOf(controller.get())
        assertEquals("it stopped itself with the start it had handled", 1, shadow.stopSelfId)

        // Android has not yet destroyed it when the next reply's start arrives (stopSelf(1) is then ignored).
        controller.again("otto", "Otto", "r2", startId = 2)
        idle()
        assertEquals("the reply that arrived as it stopped was spoken", listOf("r1", "r2"), voice!!.spoken)
        assertEquals("and the next stop is for the newer start", 2, shadow.stopSelfId)
    }

    @Test fun `couldn't speak names the bot whose reply failed, not the first one the player was started for`() {
        playerThat(models = false)
        val controller = service("otto", "Otto", "r1")
        controller.startCommand(0, 1)
        controller.again("rose", "Rose", "r2", startId = 2)
        idle()

        val manager = context.getSystemService(NotificationManager::class.java)
        val title = shadowOf(manager).allNotifications.map { it.extras.getString(Notification.EXTRA_TITLE).orEmpty() }
        assertTrue("one of them names Rose: $title", title.any { it.contains("Rose") })
        // The notification for the second reply replaces the first (one id): what is left names the bot that failed last.
        val shown = shadowOf(manager).getNotification(7_225)!!.extras.getString(Notification.EXTRA_TITLE).orEmpty()
        assertTrue("it names Rose, whose reply failed last: $shown", shown.contains("Rose"))
        assertFalse("and not Otto: $shown", shown.contains("Otto"))
    }

    @Test fun `a malformed start while a reply is playing leaves it playing, and the service still stops when it is done`() {
        lateinit var holding: HoldingVoice
        ReplyPlaybackService.newPlayer = { _, scope, voiceFor, _, onIdle, onProblem ->
            ReplyPlayer(scope, { HoldingVoice(it).also { v -> holding = v } }, voiceFor, onIdle, onProblem)
        }
        val controller = service("otto", "Otto", "r1")
        controller.startCommand(0, 1)
        idle()
        assertEquals(listOf("r1"), holding.spoken)
        val shadow = shadowOf(controller.get())

        // A start with nothing to play arrives (a stale or broken intent): it must not stop the reply that is playing.
        controller.get().onStartCommand(android.content.Intent(context, ReplyPlaybackService::class.java), 0, 2)
        idle()
        assertFalse("the service is still there, the reply still playing", shadow.isStoppedBySelf)

        holding.finish("r1")
        idle()
        assertTrue("and it stops when the reply is done", shadow.isStoppedBySelf)
        assertEquals("with the id of the latest start, so Android honours it", 2, shadow.stopSelfId)
    }

    @Test fun `a malformed start with nothing playing stops the service`() {
        playerThat(models = true)
        val controller = service("otto", "Otto", "r1")
        controller.get().onStartCommand(android.content.Intent(context, ReplyPlaybackService::class.java), 0, 1)
        idle()
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertEquals(1, shadowOf(controller.get()).stopSelfId)
    }
}
