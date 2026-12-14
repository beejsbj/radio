package dev.burooj.cockpitradio.ui

import android.Manifest
import android.app.Application
import android.content.ComponentCallbacks2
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
import dev.burooj.cockpitradio.voice.MessageSettings
import dev.burooj.cockpitradio.voice.MessageMic
import dev.burooj.cockpitradio.voice.MicListener
import dev.burooj.cockpitradio.voice.VoiceMessageRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-262: with the spoken trigger on, pausing the conversation screen (the notification shade, a dialog) turns the
 * microphone off but keeps the speech models loaded; stopping the screen frees them as before.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class VoiceMessagePauseTest {
    @get:Rule val compose = createComposeRule()

    private val app: Application = RuntimeEnvironment.getApplication()
    private val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
    private val store = ConversationStore(AndroidSqlDatabase.open(app, "pause-test.db"), clock = { "2026-12-14T10:00:00.000Z" })
    private val rose = Bot("rose", "Rose", null, null, null, false)

    private class FakeMic : MessageMic {
        var open = false
        var released = false
        var prepares = 0
        override suspend fun prepare(): Boolean { prepares++; return true }
        override fun open(): Boolean { open = true; return true }
        override fun close() { open = false }
        override fun release() { open = false; released = true }
    }

    @Before fun setUp() {
        RadioGraph.install(RadioGraph(store, backend, Outbox(store, backend), OutboxScheduler.None))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        MessageSettings(app).spokenTrigger = true
    }

    @After fun tearDown() {
        RadioGraph.install(null)
        MessageSettings(app).spokenTrigger = false
    }

    private class Screen(val registry: LifecycleRegistry, val mics: MutableList<FakeMic>)

    private fun showScreen(): Screen {
        lateinit var registry: LifecycleRegistry
        val owner = object : LifecycleOwner { override val lifecycle: Lifecycle get() = registry }
        registry = LifecycleRegistry.createUnsafe(owner)
        registry.currentState = Lifecycle.State.RESUMED
        val mics = mutableListOf<FakeMic>()
        val model = RadioViewModel(backend, store, Outbox(store, backend))

        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                rememberVoiceMessages(model, rose, newRuntime = { _, onSend, onDraft, _ ->
                    VoiceMessageRuntime(
                        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                        clock = { System.nanoTime() / 1_000_000 },
                        newMic = { _: MicListener -> FakeMic().also { mics += it } },
                        onSend = onSend, onDraft = onDraft,
                    )
                })
            }
        }
        return Screen(registry, mics)
    }

    private fun settle() { compose.waitForIdle(); shadowOf(Looper.getMainLooper()).idle() }

    @Test fun `a pause turns the microphone off and keeps the models, a resume turns it on again, and a stop frees everything`() {
        val (registry, mics) = showScreen().let { it.registry to it.mics }
        settle()
        assertEquals(1, mics.size)
        assertTrue("listening for the phrase", mics.single().open)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.STARTED } // paused: the notification shade
        settle()
        assertFalse("the microphone is off", mics.single().open)
        assertFalse("and the models are still loaded", mics.single().released)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.RESUMED } // back
        settle()
        assertEquals("no second recogniser", 1, mics.size)
        assertEquals("the models were loaded once", 1, mics.single().prepares)
        assertTrue("listening again", mics.single().open)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.CREATED } // stopped: Burooj left the app
        settle()
        assertTrue("stopped: freed", mics.single().released && !mics.single().open)
    }

    // PR #47 review (Haiku 2): the models stay loaded while the screen is paused, not for ever: when the phone is short of
    // memory, a paused screen gives them up (and loads them again on its next visit).
    @Test fun `a paused screen gives the models up when the phone runs short of memory`() {
        val (registry, mics) = showScreen().let { it.registry to it.mics }
        settle()
        compose.runOnUiThread { registry.currentState = Lifecycle.State.STARTED }
        settle()
        assertFalse(mics.single().released)

        compose.runOnUiThread { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) }
        settle()
        assertTrue("freed under memory pressure", mics.single().released)

        compose.runOnUiThread { registry.currentState = Lifecycle.State.RESUMED }
        settle()
        assertEquals("a new recogniser for the next visit", 2, mics.size)
        assertTrue("listening again", mics.last().open)
    }

    @Test fun `a screen in front keeps the models, and keeps listening, when the phone runs short of memory`() {
        val (_, mics) = showScreen().let { it.registry to it.mics }
        settle()

        compose.runOnUiThread { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) }
        settle()
        assertFalse("still loaded", mics.single().released)
        assertTrue("still listening", mics.single().open)
    }
}
