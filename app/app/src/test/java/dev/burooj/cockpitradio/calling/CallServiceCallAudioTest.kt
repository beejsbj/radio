package dev.burooj.cockpitradio.calling

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.media.AudioManager.MODE_NORMAL
import android.media.AudioManager.MODE_RINGTONE
import android.os.Looper
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.WithoutJudge
import dev.burooj.cockpitradio.feel.FeelStore
import kotlinx.coroutines.CompletableDeferred
import org.robolectric.util.ReflectionHelpers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import dev.burooj.cockpitradio.settings.RadioSettings
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * T-273, PR #55 review (Sonnet 1, Opus 5): the call service gives the phone's audio back on every way a
 * call stops: End, the service destroyed, the call's own end, and a start that fails. And a phone call
 * holds the call in its notification and, when it ends, the call picks up again.
 *
 * A call that is still looking up its bot's voice is already a call to Android, so these drive the service
 * through that start with a fake [CallAudioDevices]; a real [CallRuntime] would need a backend and the
 * speech models. The call's own end is [CallService.callEnded], which the runtime's onEnded posts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallServiceCallAudioTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val audio = FakeCallAudio()
    private val lookup = CompletableDeferred<String>()
    private var resumed = 0

    private fun resetCalls() { Calls.startAbandoned(); Calls.ended() }

    @Before fun swapIn() {
        resetCalls()
        CallService.callAudioDevices = { audio }
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        CallService.afterPhoneCall = { resumed++ }
    }

    // Every service this class starts is destroyed when its test ends (T-285). A test that stopped nothing left a
    // start job looking up its voice on Dispatchers.IO; when that job got to `CallService.voiceLookup` after
    // swapBack() had put the real one back (which answers "" when it fails, never throws), it began a real call
    // and set the process-wide Calls.current in whatever test ran next, and that test's start found "a call is
    // already running" and never claimed the audio. onDestroy cancels the service's scope, so no job outlives its test.
    private val built = mutableListOf<ServiceController<CallService>>()

    @After fun swapBack() {
        built.forEach { runCatching { it.destroy() } }
        built.clear()
        lookup.cancel()
        CallService.startRuntime = { it.start() }
        CallService.callAudioDevices = ::PlatformCallAudio
        CallService.voiceLookup = ::lookupVoice
        CallService.afterPhoneCall = { Calls.current.value?.resumeAfterHold() }
        resetCalls()
        // A call that began here built the process's RadioSettings over this test's context; leaving it would hand
        // RadioSettingsTest a store over a context that is gone (CI, PR #8 round 4).
        RadioSettings.forgetForTest()
    }

    private fun starting(): ServiceController<CallService> =
        Robolectric.buildService(CallService::class.java, CallService.startIntent(context, "otto", "Otto", null))
            .create().startCommand(0, 1)
            .also { built += it }
            .also {
                // T-285: say why when this fails (it did, on CI, for two different reasons). stoppedBySelf: the start job already
                // gave the audio back; callsCurrent: a call was already running, so this start never claimed it (a service an
                // earlier test left behind); the service's warnings and errors say if its audio could not be set up.
                val why = org.robolectric.shadows.ShadowLog.getLogs().filter { it.type >= android.util.Log.WARN }
                    .joinToString(" | ") { "${it.tag}: ${it.msg} ${it.throwable?.let { t -> t.javaClass.simpleName + ": " + t.message }.orEmpty()}" }
                assertEquals("a starting call is already in communication mode [stoppedBySelf=${shadowOf(it.get()).isStoppedBySelf} callsCurrent=${Calls.current.value != null} radioRequest=${audio.radioRequest} logs=$why]", MODE_IN_COMMUNICATION, audio.mode)
            }

    @Test fun servicePassesTheSavedAdmissionAtStartToTheRuntime() {
        val store = FeelStore.get(context)
        val previous = store.current
        var started: CallRuntime? = null
        CallService.startRuntime = { started = it } // stop before speech models or network
        try {
            store.update { it.copy(withoutJudge = WithoutJudge.NameOnly) }
            val expected = store.current.callSettings()
            assertEquals(WithoutJudge.NameOnly, expected.withoutJudge)
            starting()
            store.update { it.copy(withoutJudge = WithoutJudge.Open) }
            lookup.complete("v")
            val deadline = System.currentTimeMillis() + 5_000
            while (started == null && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(expected, ReflectionHelpers.getField<CallSettings>(checkNotNull(started), "settings"))
        } finally {
            store.update { previous }
        }
    }

    private fun assertAudioGivenBack() {
        assertEquals("Radio's mode request withdrawn", MODE_NORMAL, audio.radioRequest)
        assertNull("the route cleared", audio.routed)
        assertEquals("nothing left listening", 0, audio.modeWatchers.size + audio.outputWatchers.size)
    }

    private val shownNotification: Notification?
        get() = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(21)

    @Test fun `End gives the audio back`() {
        val controller = starting()

        controller.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)

        assertAudioGivenBack()
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
    }

    @Test fun `the service destroyed gives the audio back`() {
        val controller = starting()

        controller.destroy()

        assertAudioGivenBack()
    }

    @Test fun `the call's own end gives the audio back, and a phone call reported after it posts nothing`() {
        val service = starting().get()
        Calls.startAbandoned()

        service.callEnded()

        assertAudioGivenBack()
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
        // A mode change Android queued before the call stopped arrives now (Sonnet 4, Opus 2): a CallStyle
        // notification posted from a service that is no longer foreground is refused, and the app would crash.
        audio.everModeWatchers.forEach { it(MODE_RINGTONE) }
        assertNull("nothing posted after the end", shownNotification)
    }

    @Test fun `the runtime's end reaches the service on the main thread`() {
        val service = starting().get()
        Calls.startAbandoned()

        Thread { service.whenEnded { null }() }.apply { start(); join() }
        shadowOf(Looper.getMainLooper()).idle()

        assertAudioGivenBack()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun `a start that fails gives the audio back`() {
        // The lookup breaks only once starting() has seen the call in communication mode (T-285). Throwing at
        // once raced that check: the start job hops to Dispatchers.IO twice, and when both hops finished before
        // startCommand returned (a slow CI runner), the service had already given the audio back and the
        // check failed, though the service did exactly what this test asserts a moment later.
        val service = starting().get()
        lookup.completeExceptionally(IllegalStateException("the lookup broke"))

        val deadline = System.currentTimeMillis() + 5_000
        while (!shadowOf(service).isStoppedBySelf && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertAudioGivenBack()
    }

    // PR #8 round 4 (Opus): the phone call's hold is reported before the call has begun (the voice lookup is still
    // out), when Calls.current is empty. The call that begins afterwards must still be told.
    // T-293 (Opus (b), PR #8 round 4): the flag alone doesn't show the engine is told. The engine ignores every event
    // before CallStarted, which start() posts, so the hold must be told after start(): checked by the flag's value then.
    @Test fun `a phone call that came while the call was still starting holds the call that begins`() {
        val started = mutableListOf<CallRuntime>()
        var heldWhenStarted: Boolean? = null
        CallService.startRuntime = { heldWhenStarted = it.phoneHeld; started += it }
        try {
            starting()
            audio.phone(MODE_RINGTONE)
            lookup.complete("v")

            val deadline = System.currentTimeMillis() + 5_000
            while (Calls.current.value == null && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            val runtime = checkNotNull(Calls.current.value) { "the call never began" }
            assertEquals("not told before start(), where the engine would drop it", false, heldWhenStarted)
            assertTrue("the call that began is held", runtime.phoneHeld)
            // T-294: the screen hears it too (CallUiState.held draws "On hold: phone call"), and hears it end.
            assertTrue("the screen's state says held", runtime.state.value.held)
            runtime.resumeAfterHold()
            assertFalse("the screen's state says no longer held", runtime.state.value.held)
            runtime.holdBegan()
            assertTrue("held again by the next phone call", runtime.state.value.held)
        } finally {
            CallService.startRuntime = { it.start() }
        }
    }

    @Test fun `a phone call holds the call in its notification, and its end picks the call up again`() {
        starting()

        audio.phone(MODE_RINGTONE)
        assertEquals("On hold: phone call", shownNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(0, resumed)

        audio.phone(MODE_NORMAL)
        assertEquals("Ongoing call", shownNotification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals("the call picks up once", 1, resumed)
        assertEquals(MODE_IN_COMMUNICATION, audio.mode)
    }
}
