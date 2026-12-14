package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.call.OutputRoute
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.voice.ReplyPlaybackService
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-224: a voice reply that arrives as a push is spoken at once when a headset is connected or the speaker is
 * allowed; otherwise its notification speaks it when tapped. A typed message's reply is never spoken.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class PushHandlerVoiceTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "push-voice-test.db"), clock = { "2026-12-13T10:00:00.000Z" })
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val played = mutableListOf<PushPayload>()
    private var allowStart = true

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        runBlocking { store.saveBots(listOf(Bot("otto", "Otto", null, "hsl(184 68% 58%)", null, true))) }
        VisibleConversation.botId = null
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        PushHandler.startPlayback = { _, payload, _ -> if (allowStart) { played += payload; true } else false }
        ReplyPlaybackService.callRunning = { false }
    }

    @After fun tearDown() {
        RadioGraph.install(null)
        VisibleConversation.botId = null
        PushHandler.route = { dev.burooj.cockpitradio.voice.AudioRoutes.current(it) }
        ReplyPlaybackService.callRunning = { dev.burooj.cockpitradio.calling.Calls.current.value != null }
        ReplyPlaybackService.callStarted = { dev.burooj.cockpitradio.calling.Calls.current.map { it != null }.distinctUntilChanged() }
        ReplyPlaybackService.newPlayer = { c, s, v, e, i, p -> dev.burooj.cockpitradio.voice.ReplyPlayer.create(c, s, v, e, i, p) }
        PushHandler.startPlayback = { c, p, n -> ReplyPlaybackService.start(c, p.botId, n, p.messageId, p.text) }
    }

    private fun route(headset: Boolean = false, speaker: Boolean = false) {
        PushHandler.route = { OutputRoute(headset, speaker) }
    }

    private fun push(voice: Boolean, text: String = "Two meetings today.") =
        """{"v":0,"kind":"reply","bot":"otto","message_id":"m_1","text":"$text"${if (voice) ""","voice":true""" else ""}}""".toByteArray()

    /** The service the notification's tap starts, or null when it opens Radio. */
    private fun tapStarts(): String? {
        val tap = shadowOf(manager.activeNotifications.single().notification.contentIntent)
        return if (tap.isForegroundService || tap.isService) tap.savedIntent.component?.className else null
    }

    @Test fun `on a headset a voice reply is spoken at once, and its notification still shows the words and opens Radio`() {
        route(headset = true)
        assertTrue(PushHandler.handle(context, push(voice = true)))
        assertEquals(listOf("m_1"), played.map { it.messageId })
        assertNull("nothing to tap to play: it is already playing", tapStarts())
    }

    @Test fun `with the speaker allowed a voice reply is spoken too`() {
        route(speaker = true)
        PushHandler.handle(context, push(voice = true))
        assertEquals(1, played.size)
    }

    @Test fun `with no headset and the speaker off a voice reply is a notification that plays when tapped`() {
        route()
        assertTrue(PushHandler.handle(context, push(voice = true)))
        assertTrue("nothing plays by itself", played.isEmpty())
        assertEquals(ReplyPlaybackService::class.java.name, tapStarts())
        val tap = shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent
        assertEquals("m_1", tap.getStringExtra(ReplyPlaybackService.EXTRA_MESSAGE_ID))
        assertEquals("Two meetings today.", tap.getStringExtra(ReplyPlaybackService.EXTRA_TEXT))
        assertEquals("otto", tap.getStringExtra(ReplyPlaybackService.EXTRA_BOT))
    }

    @Test fun `when Android won't start playback from the background the notification plays it on tap instead`() {
        route(headset = true)
        allowStart = false
        assertTrue(PushHandler.handle(context, push(voice = true)))
        assertEquals(ReplyPlaybackService::class.java.name, tapStarts())
    }

    @Test fun `a typed message's reply is never spoken, on a headset or off, and its notification opens Radio`() {
        route(headset = true, speaker = true)
        assertTrue(PushHandler.handle(context, push(voice = false)))
        assertTrue(played.isEmpty())
        assertNull(tapStarts())
    }

    @Test fun `a voice reply for the conversation on screen is left to the screen`() {
        route(headset = true)
        VisibleConversation.botId = "otto"
        assertFalse(PushHandler.handle(context, push(voice = true)))
        assertTrue(played.isEmpty())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun `the push says whether the reply is a voice reply, and an older plugin's push is not`() {
        assertTrue(PushPayload.parse(push(voice = true))!!.voice)
        assertFalse(PushPayload.parse(push(voice = false))!!.voice)
    }

    @Test fun `while a call runs a voice reply is a plain notification, so nothing starts and nothing plays on tap either`() {
        route(headset = true)
        ReplyPlaybackService.callRunning = { true }
        assertTrue(PushHandler.handle(context, push(voice = true)))
        assertTrue("no playback service started over the call", played.isEmpty())
        assertNull("and the tap opens Radio rather than speaking", tapStarts())
    }

    @Test fun `a voice reply that a push spoke, or only announced, is remembered as heard, and a typed one is not`() {
        route(headset = true)
        PushHandler.handle(context, push(voice = true))
        assertTrue(runBlocking { store.isHeard("otto", "m_1") })

        route()
        PushHandler.handle(context, """{"v":0,"kind":"reply","bot":"otto","message_id":"m_2","text":"x","voice":true}""".toByteArray())
        assertTrue("announced by a notification counts too", runBlocking { store.isHeard("otto", "m_2") })

        PushHandler.handle(context, """{"v":0,"kind":"reply","bot":"otto","message_id":"m_3","text":"typed"}""".toByteArray())
        assertFalse(runBlocking { store.isHeard("otto", "m_3") })
    }

    @Test fun `a push marks the reply heard before playback starts, so the screen can never speak it a second time`() {
        route(headset = true)
        var heardWhenPlaybackStarted: Boolean? = null
        PushHandler.startPlayback = { _, _, _ ->
            heardWhenPlaybackStarted = runBlocking { store.isHeard("otto", "m_1") }
            true
        }
        PushHandler.handle(context, push(voice = true))
        assertEquals(true, heardWhenPlaybackStarted)
    }

    @Test fun `an older notification tapped during a call speaks nothing`() {
        ReplyPlaybackService.callRunning = { true }
        val service = org.robolectric.Robolectric.buildService(
            ReplyPlaybackService::class.java,
            ReplyPlaybackService.playIntent(context, "otto", "Otto", "m_1", "Two meetings today."),
        ).create()
        service.startCommand(0, 1)
        assertTrue("the service stopped itself without playing", shadowOf(service.get()).isStoppedBySelf)
    }

    /** A voice that keeps speaking until it is stopped, like a long reply on a headset. */
    private class LongVoice(private val listener: dev.burooj.cockpitradio.voice.SpeechListener) : dev.burooj.cockpitradio.voice.ReplyVoice {
        val spoken = mutableListOf<String>()
        var stops = 0
        private var current: String? = null
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) { spoken += utteranceId; current = utteranceId }
        override fun stop() { stops++; current?.let { listener.onFinished(it) }; current = null }
        override fun release() = Unit
    }

    @Test fun `a call that starts while a pushed reply is playing stops the service and nothing queued plays during the call`() {
        val call = kotlinx.coroutines.flow.MutableStateFlow(false)
        ReplyPlaybackService.callStarted = { call }
        lateinit var voice: LongVoice
        ReplyPlaybackService.newPlayer = { _, scope, voiceFor, _, onIdle, onProblem ->
            dev.burooj.cockpitradio.voice.ReplyPlayer(scope, { LongVoice(it).also { v -> voice = v } }, voiceFor, onIdle, onProblem)
        }
        val service = org.robolectric.Robolectric.buildService(
            ReplyPlaybackService::class.java,
            ReplyPlaybackService.playIntent(context, "otto", "Otto", "m_1", "A long reply."),
        ).create()
        service.startCommand(0, 1)
        // A second reply arrives and waits behind the first.
        service.get().onStartCommand(ReplyPlaybackService.playIntent(context, "otto", "Otto", "m_2", "Queued."), 0, 2)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(listOf("m_1"), voice.spoken)
        assertFalse("still speaking, so the service is still running", shadowOf(service.get()).isStoppedBySelf)

        call.value = true
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals("what was playing was stopped", 1, voice.stops)
        assertEquals("and the queued reply never played", listOf("m_1"), voice.spoken)
        assertTrue("and the service stopped itself", shadowOf(service.get()).isStoppedBySelf)
    }

    @Test fun `a notification tapped during a call goes foreground before it stops itself, and stopping never happens in onCreate`() {
        ReplyPlaybackService.callRunning = { true }
        ReplyPlaybackService.callStarted = { kotlinx.coroutines.flow.MutableStateFlow(true) }
        val controller = org.robolectric.Robolectric.buildService(
            ReplyPlaybackService::class.java,
            ReplyPlaybackService.playIntent(context, "otto", "Otto", "m_1", "A reply."),
        )
        controller.create()
        val shadow = shadowOf(controller.get())
        // Stopping a service started with startForegroundService before it calls startForeground makes Android crash the app.
        assertFalse(
            "stopped itself in onCreate, before onStartCommand called startForeground",
            shadow.isStoppedBySelf && shadow.lastForegroundNotification == null,
        )
        controller.startCommand(0, 1)
        assertTrue("then it stopped", shadow.isStoppedBySelf)
        assertTrue("it went foreground before it stopped (stopping removes the notification, not its id)", shadow.lastForegroundNotificationId != 0)
    }

    @Test fun `a call that is already running when a reply is tapped stops the service after going foreground, whichever way it finds out`() {
        ReplyPlaybackService.callRunning = { false } // the watcher finds out, not the start check
        ReplyPlaybackService.callStarted = { kotlinx.coroutines.flow.MutableStateFlow(true) }
        ReplyPlaybackService.newPlayer = { _, scope, voiceFor, _, onIdle, onProblem ->
            dev.burooj.cockpitradio.voice.ReplyPlayer(scope, { LongVoice(it) }, voiceFor, onIdle, onProblem)
        }
        val controller = org.robolectric.Robolectric.buildService(
            ReplyPlaybackService::class.java,
            ReplyPlaybackService.playIntent(context, "otto", "Otto", "m_1", "A reply."),
        )
        controller.create()
        val shadow = shadowOf(controller.get())
        assertFalse("not stopped before it has been started", shadow.isStoppedBySelf)
        controller.startCommand(0, 1)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(shadow.isStoppedBySelf)
        assertTrue("it went foreground before it stopped (stopping removes the notification, not its id)", shadow.lastForegroundNotificationId != 0)
    }
}
