package dev.burooj.cockpitradio.calling

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.media.AudioManager.MODE_NORMAL
import android.media.AudioManager.MODE_RINGTONE
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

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
    private val registrar = CallService.telecomRegistrar
    private val audio = FakeCallAudio()
    private val lookup = CompletableDeferred<String>()
    private var resumed = 0

    private fun resetCalls() { Calls.startAbandoned(); Calls.ended() }

    @Before fun swapIn() {
        resetCalls()
        // This suite exercises T-273 even in a private build with Telecom available.
        CallService.telecomRegistrar = { null }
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
        CallService.telecomRegistrar = registrar
        CallService.callAudioDevices = ::PlatformCallAudio
        CallService.voiceLookup = ::lookupVoice
        CallService.afterPhoneCall = { Calls.current.value?.resumeAfterHold() }
        resetCalls()
        // A call that began here built the process's RadioSettings over this test's context; leaving it would hand
        // RadioSettingsTest a store over a context that is gone (CI, PR #8 round 4).
        RadioSettings.forgetForTest()
    }

    private fun starting(expectedMode: Int = MODE_IN_COMMUNICATION): ServiceController<CallService> =
        Robolectric.buildService(CallService::class.java, CallService.startIntent(context, "otto", "Otto", null))
            .create().startCommand(0, 1)
            .also { built += it }
            .also {
                // T-285: say why when this fails (it did, on CI, for two different reasons). stoppedBySelf: the start job already
                // gave the audio back; callsCurrent: a call was already running, so this start never claimed it (a service an
                // earlier test left behind); the service's warnings and errors say if its audio could not be set up.
                val why = org.robolectric.shadows.ShadowLog.getLogs().filter { it.type >= android.util.Log.WARN }
                    .joinToString(" | ") { "${it.tag}: ${it.msg} ${it.throwable?.let { t -> t.javaClass.simpleName + ": " + t.message }.orEmpty()}" }
                assertEquals("unexpected audio mode at startup [stoppedBySelf=${shadowOf(it.get()).isStoppedBySelf} callsCurrent=${Calls.current.value != null} radioRequest=${audio.radioRequest} logs=$why]", expectedMode, audio.mode)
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

    private fun finishLookup(pending: CompletableDeferred<String> = lookup): CallRuntime {
        pending.complete("v")
        val deadline = System.currentTimeMillis() + 5_000
        while (Calls.current.value == null && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return checkNotNull(Calls.current.value) { "the call never began" }
    }

    @LooperMode(LooperMode.Mode.PAUSED)
    @Test fun `a queued end cannot take the next call's audio or let an install through during lookup`() {
        // Invoke the service's actual per-runtime callback, including its captured notification
        // follower, without starting speech models or a connection to a bot.
        fun retire(runtime: CallRuntime) {
            val ended = ReflectionHelpers.getField<() -> Unit>(runtime, "onEnded")
            Thread { ended() }.apply { start(); join() }
            assertNull(Calls.current.value)
        }

        val secondLookup = CompletableDeferred<String>()
        CallService.startRuntime = { }
        try {
            val service = starting().get()
            val first = finishLookup()
            val oldMode = audio.modeWatchers.single()
            retire(first)
            // The next start reaches the main thread ahead of the posted cleanup.
            CallService.voiceLookup = { _, _, _ -> secondLookup.await() }
            service.onStartCommand(CallService.startIntent(context, "rose", "Rose", null), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("the old cleanup stopped the next call", shadowOf(service).isStoppedBySelf)
            assertFalse(shadowOf(service).isForegroundStopped)
            assertEquals(MODE_IN_COMMUNICATION, audio.radioRequest)
            assertTrue(Calls.isActive)
            val reserved = Calls.reserveInstall()
            if (reserved) Calls.releaseInstall()
            assertFalse("no update during the second lookup", reserved)

            oldMode(MODE_RINGTONE)
            val second = finishLookup(secondLookup)
            assertEquals("rose", second.state.value.botId)
            assertFalse("an old watcher held the new call", second.phoneHeld)
            audio.phone(MODE_RINGTONE)
            assertTrue("the new watcher still works", second.phoneHeld)

            retire(second)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertAudioGivenBack()
            assertTrue(Calls.reserveInstall())
            Calls.releaseInstall()
        } finally {
            secondLookup.cancel()
            CallService.startRuntime = { it.start() }
        }
    }

    // PR #8 round 4 (Opus): the phone call's hold is reported before the call has begun (the voice lookup is still
    // out), when Calls.current is empty. The call that begins afterwards must still be told.
    // Block the microphone before launching prepare(). PhoneHoldDuringStartupTest also checks that
    // the engine hears the hold after CallStarted and survives the idle deadline (T-293).
    @Test fun `a phone call that came while the call was still starting holds the call that begins`() {
        val started = mutableListOf<CallRuntime>()
        var heldWhenStarted: Boolean? = null
        CallService.startRuntime = { heldWhenStarted = it.phoneHeld; started += it }
        try {
            starting()
            audio.phone(MODE_RINGTONE)
            val runtime = finishLookup()
            assertEquals("the microphone is held before startup can race the service", true, heldWhenStarted)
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

    @Implements(NotificationManager::class)
    class RefusingNotifications {
        companion object { val heldWhenRefused = mutableListOf<Boolean?>() }

        @Implementation fun getNotificationChannel(id: String) = NotificationChannel(id, "Calls", NotificationManager.IMPORTANCE_LOW)

        @Implementation fun notify(id: Int, notification: Notification) {
            // Allow the initial foreground notification, then reject the hold and the return.
            val held = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "On hold: phone call"
            if (id == 21 && (held || heldWhenRefused.isNotEmpty())) {
                heldWhenRefused += Calls.current.value?.phoneHeld
                throw SecurityException("Synthetic notification refusal")
            }
        }
    }

    @Config(shadows = [RefusingNotifications::class])
    @Test fun `a refused notification cannot prevent an active call from holding or returning`() =
        refusedNotification(alreadyRinging = false)

    @Config(shadows = [RefusingNotifications::class])
    @Test fun `a refused notification at startup cannot lose the watcher that releases a hold`() =
        refusedNotification(alreadyRinging = true)

    private fun refusedNotification(alreadyRinging: Boolean) {
        RefusingNotifications.heldWhenRefused.clear()
        var heldWhenStarted: Boolean? = null
        CallService.startRuntime = { heldWhenStarted = it.phoneHeld }
        CallService.afterPhoneCall = { Calls.current.value?.resumeAfterHold() }
        try {
            if (alreadyRinging) audio.phone(MODE_RINGTONE)
            starting(if (alreadyRinging) MODE_RINGTONE else MODE_IN_COMMUNICATION)
            val runtime = finishLookup()
            assertEquals(alreadyRinging, heldWhenStarted)
            if (!alreadyRinging) audio.phone(MODE_RINGTONE)
            assertTrue(runtime.phoneHeld)
            assertTrue(runtime.state.value.held)
            audio.phone(MODE_NORMAL)
            assertFalse(runtime.phoneHeld)
            assertFalse(runtime.state.value.held)
            assertEquals(listOf(if (alreadyRinging) null else true, false), RefusingNotifications.heldWhenRefused)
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
