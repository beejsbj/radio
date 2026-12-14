package dev.burooj.cockpitradio.ui

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.voice.ReplyPlayer
import dev.burooj.cockpitradio.voice.ReplyVoice
import dev.burooj.cockpitradio.voice.SpeechListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-263: the conversation screen's own player stops speaking when the screen is stopped (Burooj leaves the app). The
 * helper has its own test; this one is on the screen itself, so deleting the wiring turns it red.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceMessageStopHushTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(context, "stop-hush-test.db"), clock = { "2026-12-14T10:00:00.000Z" })
    private val rose = Bot("rose", "Rose", null, null, null, false)

    /** Speaks until it is stopped, like a long reply. */
    private class LongVoice(private val listener: SpeechListener) : ReplyVoice {
        val spoken = mutableListOf<String>()
        var stops = 0
        private var current: String? = null
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) { spoken += utteranceId; current = utteranceId }
        override fun stop() { stops++; current?.let { listener.onFinished(it) }; current = null }
        override fun release() = Unit
    }

    @Before fun setUp() {
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
    }

    @After fun tearDown() = RadioGraph.install(null)

    @Test fun `leaving the app hushes the reply this screen is speaking and drops what was queued, and pausing does not`() {
        lateinit var registry: LifecycleRegistry
        val owner = object : LifecycleOwner { override val lifecycle: Lifecycle get() = registry }
        registry = LifecycleRegistry.createUnsafe(owner)
        registry.currentState = Lifecycle.State.RESUMED
        lateinit var player: ReplyPlayer
        lateinit var voice: LongVoice
        val model = RadioViewModel(backend, store, Outbox(store, backend))

        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                rememberVoiceMessages(model, rose) { _, _, voiceFor ->
                    ReplyPlayer(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { LongVoice(it).also { v -> voice = v } }, voiceFor)
                        .also { player = it }
                }
            }
        }
        compose.runOnIdle {
            player.play("rose", "r1", "A long reply.")
            player.play("rose", "r2", "Queued behind it.")
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("r1"), voice.spoken)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.STARTED } // paused: the notification shade
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a pause is not a stop: the reply goes on", 0, voice.stops)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.CREATED } // stopped: Burooj left the app
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the reply that was playing was stopped", 1, voice.stops)
        assertEquals("and the queued one never played", listOf("r1"), voice.spoken)
        assertNull(player.state.value.playing)
    }
}
