package dev.burooj.cockpitradio.calling

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioManager.MODE_IN_CALL
import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.media.AudioManager.MODE_NORMAL
import android.os.Handler
import android.os.Looper
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallException
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.CallVoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class CallServiceTelecomTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val original = CallService.telecomRegistrar
    private val fake = FakeTelecom()
    private val audio = FakeCallAudio()
    private val lookup = CompletableDeferred<String>()
    private var controller: ServiceController<CallService>? = null
    private var startedHeld: Boolean? = null
    /** How many times the ordinary path took over the call's audio: only it watches the outputs. */
    private val localStarts get() = audio.everOutputWatchers.size

    @Before fun setup() {
        Calls.ended()
        Calls.startAbandoned()
        CallService.telecomRegistrar = { fake }
        CallService.callAudioDevices = { audio }
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        CallService.startRuntime = { startedHeld = it.phoneHeld }
    }

    @After fun teardown() {
        controller?.destroy()
        fake.admit.complete(Unit)
        fake.finished.complete(Unit)
        fake.onRegistered = {}
        lookup.cancel()
        CallService.telecomRegistrar = original
        CallService.callAudioDevices = ::PlatformCallAudio
        CallService.voiceLookup = ::lookupVoice
        CallService.startRuntime = { it.start() }
        Calls.startAbandoned()
        Calls.ended()
        RadioSettings.forgetForTest()
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for service", done())
    }

    private fun start(): TelecomCall {
        controller = Robolectric.buildService(CallService::class.java,
            CallService.startIntent(context, "test", "Test", null)).create().startCommand(0, 1)
        until { fake.callbacks.isCompleted }
        return runBlocking { fake.callbacks.await() }
    }

    @Test fun registrationRequiresAnExplicitBuildOptIn() {
        assertTrue(original(context) is AndroidTelecom)
    }

    @Config(sdk = [33])
    @Test fun legacyServiceIsNeverRequired() {
        assertNull(original(context))
    }

    @Test fun holdDuringLookupReachesRuntimeBeforeStartAndManualHoldIsNotReleased() {
        val call = start()
        fake.admit.complete(Unit)
        until { fake.activations == 1 }
        runBlocking { call.inactive(true) }
        val shown = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(21)
        assertEquals(Notification.CATEGORY_CALL, shown.category)
        assertEquals("On hold: phone call", shown.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        lookup.complete("test")
        until { startedHeld != null }
        assertEquals(true, startedHeld)
        val runtime = checkNotNull(Calls.current.value)
        runBlocking { call.inactive(false) }
        assertFalse(runtime.phoneHeld)
        runtime.holdBegan()
        runBlocking { call.inactive(true); call.inactive(false) }
        assertTrue(runtime.phoneHeld)
        assertEquals(0, localStarts)
    }

    @Test fun addCallThrowStartsLocalAudioImmediatelyEvenBeforeVoiceLookup() {
        start()
        fake.admit.completeExceptionally(IllegalStateException("refused"))
        until { localStarts == 1 }
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.radioRequest)
        audio.phone(AudioManager.MODE_RINGTONE)
        lookup.complete("test")
        until { startedHeld != null }
        assertEquals(true, startedHeld)
        audio.phone(AudioManager.MODE_NORMAL)
        assertFalse(checkNotNull(Calls.current.value).phoneHeld)
    }

    @Test fun endDuringRegistrationCannotStartCaptureOrFallback() {
        val call = start()
        lookup.complete("test")
        controller!!.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)
        fake.admit.complete(Unit)
        until { fake.finished.isCompleted }
        runBlocking { call.inactive(true) }
        assertNull(Calls.current.value)
        assertFalse(Calls.isActive)
        assertEquals(0, localStarts)
        assertEquals(0, fake.activations)
        assertEquals(1, fake.disconnects)
    }

    @Test fun remoteHangupDuringLookupStopsStartWithoutLocalDisconnect() {
        val call = start()
        fake.admit.complete(Unit)
        until { fake.activations == 1 }
        runBlocking { call.disconnected() }
        fake.finished.complete(Unit)
        lookup.complete("test")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(controller!!.get()).isStoppedBySelf)
        assertNull(Calls.current.value)
        assertFalse(Calls.isActive)
        assertEquals(0, fake.disconnects)
        assertEquals(0, localStarts)
    }

    @Test fun sealedInstallNeverReachesTelecomOrLocalRouting() {
        val installer = context.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
        })
        try {
            ReflectionHelpers.setField(checkNotNull(installer.getSessionInfo(id)), "sealed", true)
            controller = Robolectric.buildService(CallService::class.java,
                CallService.startIntent(context, "test", "Test", null)).create().startCommand(0, 1)
            until { shadowOf(controller!!.get()).isStoppedBySelf }
            assertFalse(Calls.isActive)
            assertFalse(fake.callbacks.isCompleted)
            assertEquals(0, localStarts)
        } finally {
            installer.abandonSession(id)
        }
    }

    @Test fun admissionTimeoutNeverStartsLocalRoutingOrCapture() {
        start()
        lookup.complete("test")
        fake.admit.completeExceptionally(CallException(CallException.ERROR_OPERATION_TIMED_OUT))
        until { shadowOf(controller!!.get()).isStoppedBySelf }
        assertFalse(Calls.isActive)
        assertNull(startedHeld)
        assertEquals(0, localStarts)
    }

    @Test fun explicitActivationRefusalWaitsForReleaseAndResamplesPhoneHold() {
        val release = CompletableDeferred<CallControlResult>()
        fake.activate = { CallControlResult.Error(CallException.ERROR_CALL_CANNOT_BE_SET_TO_ACTIVE) }
        fake.release = { release.await() }
        val call = start()
        lookup.complete("test")
        fake.admit.complete(Unit)
        until { fake.disconnects == 1 }
        assertNull(startedHeld)
        assertEquals(0, localStarts)
        audio.phone(AudioManager.MODE_IN_CALL)
        release.complete(CallControlResult.Success())
        until { startedHeld != null }
        assertEquals(true, startedHeld)
        runBlocking { call.inactive(false); call.disconnected() }
        assertTrue(checkNotNull(Calls.current.value).phoneHeld)
        audio.phone(AudioManager.MODE_NORMAL)
        assertFalse(checkNotNull(Calls.current.value).phoneHeld)
        assertEquals(1, localStarts)
    }

    /**
     * What AOSP does while Telecom has any call, held ones included: focus is locked, so Android refuses Radio's
     * requests (MediaFocusControl.canReassignAudioFocus), and the last mode stays (CallAudioModeStateMachine's
     * OtherFocusState), so a phone call's end changes nothing until Radio's held call has gone too.
     */
    private inner class Phone {
        private val main = Handler(Looper.getMainLooper())
        private var radio = false
        private var carrier = false

        init {
            fake.onRegistered = { on -> main.post { radio = on; apply(MODE_IN_COMMUNICATION) } }
        }

        private fun apply(newest: Int) {
            focus.setNextFocusRequestResponse(
                if (radio || carrier) AudioManager.AUDIOFOCUS_REQUEST_FAILED else AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            audio.phone(if (carrier) MODE_IN_CALL else if (radio) newest else MODE_NORMAL)
        }

        /** Burooj answers: Android holds Radio and connects the phone call, without waiting for Radio's answer. */
        fun answered(call: TelecomCall, modeFirst: Boolean = false) {
            carrier = true
            if (modeFirst) apply(MODE_IN_CALL)
            runBlocking { call.inactive(true) }
            if (!modeFirst) apply(MODE_IN_CALL)
        }

        fun hungUp() {
            carrier = false
            apply(audio.mode)
        }
    }

    private val focus get() = shadowOf(context.getSystemService(AudioManager::class.java))

    /** A registered, active call whose runtime has begun. */
    private fun active(): Pair<TelecomCall, CallRuntime> {
        val call = start()
        fake.admit.complete(Unit)
        lookup.complete("test")
        until { startedHeld != null }
        return call to checkNotNull(Calls.current.value)
    }

    /** Null if the call's own voice let a reply speak, else why it didn't. */
    private fun reply(runtime: CallRuntime): String? = runBlocking {
        val voice = ReflectionHelpers.getField<CallVoice>(runtime, "voice")
        withTimeout(5_000) { voice.spoken.onSubscription { voice.speak("reply", "A reply.", "") }.first() }.failed
    }

    @Test fun repliesSpeakUnderTelecomsFocusAndNeverDuringItsHold() {
        Phone()
        val (call, runtime) = active()
        until { audio.mode == MODE_IN_COMMUNICATION }
        val live = ReflectionHelpers.getField<LiveSession.Listener>(runtime, "liveEvents")
        val cues = ReflectionHelpers.getField<CallVoice>(runtime, "voice").cues
        assertNull(reply(runtime))
        var cuts = 0
        checkNotNull(live.requestFocus({}, { cuts++ })).use {
            runBlocking { call.inactive(true) }
            assertEquals(1, cuts)
            assertTrue(runtime.phoneHeld)
            assertEquals("Another app has the audio", reply(runtime))
            assertNull(live.requestFocus({}, {}))
            cues.play("fixture", "synthetic-hold", System.nanoTime())
            assertTrue(ShadowLog.getLogs().any { it.msg.contains("label=synthetic-hold reason=held") })
            runBlocking { call.inactive(false) }
            assertFalse(runtime.phoneHeld)
            cues.play("fixture", "synthetic-return", System.nanoTime())
            assertTrue(ShadowLog.getLogs().any { it.msg.contains("label=synthetic-return reason=not_rendered") })
        }
        // A reply that has ended has nothing left to cut.
        runBlocking { call.inactive(true); call.inactive(false) }
        assertEquals(1, cuts)
        assertNull(reply(runtime))
        assertNull(focus.lastAudioFocusRequest)
        assertEquals(0, localStarts)
        assertEquals(listOf("telecom: on hold", "telecom: back from hold", "telecom: on hold", "telecom: back from hold"), holds())
    }

    private fun holds() = ShadowLog.getLogsForTag("RadioCallService").map { it.msg }.filter { "hold" in it || "phone call" in it }

    @Test fun aPhoneCallsEndResumesRadioAlthoughTelecomNeverDoes() = phoneCall(modeFirst = false)
    @Test fun aHoldThatComesAfterThePhoneCallsModeIsResumedToo() = phoneCall(modeFirst = true)

    private fun phoneCall(modeFirst: Boolean) {
        val phone = Phone()
        val (call, runtime) = active()
        phone.answered(call, modeFirst)
        until { localStarts == 1 }
        // Not before its hold, which Telecom is waiting for Radio to confirm.
        assertEquals("telecom: on hold", holds().first())
        assertTrue("took the audio from the phone call", runtime.phoneHeld)
        assertEquals(MODE_NORMAL, audio.radioRequest)
        phone.hungUp()
        until { !runtime.phoneHeld }
        assertEquals(MODE_IN_COMMUNICATION, audio.radioRequest)
        // Radio is out of Telecom now, so it asks Android for focus again.
        assertNull(reply(runtime))
        assertNotNull(focus.lastAudioFocusRequest)
        assertEquals(1, fake.disconnects)
        assertTrue(Calls.current.value === runtime)
        // A second phone call is the ordinary path's.
        audio.phone(AudioManager.MODE_RINGTONE)
        assertTrue(runtime.phoneHeld)
        audio.phone(MODE_NORMAL)
        assertFalse(runtime.phoneHeld)
    }

    @Test fun aPhoneCallThatEndsBeforeTelecomLetsGoStillResumesRadio() {
        val phone = Phone()
        val gate = CompletableDeferred<CallControlResult>()
        fake.release = { gate.await() }
        val (call, runtime) = active()
        phone.answered(call)
        until { fake.disconnects == 1 }
        phone.hungUp()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Radio's held call still keeps the mode", runtime.phoneHeld)
        assertEquals(0, localStarts)
        gate.complete(CallControlResult.Success())
        until { !runtime.phoneHeld }
        assertEquals(1, localStarts)
        assertEquals(MODE_IN_COMMUNICATION, audio.radioRequest)
    }

    @Test fun endDuringAPhoneCallIsNeverResumed() {
        val phone = Phone()
        val gate = CompletableDeferred<CallControlResult>()
        fake.release = { gate.await() }
        val (call, runtime) = active()
        phone.answered(call)
        until { fake.disconnects == 1 }
        controller!!.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)
        gate.complete(CallControlResult.Success())
        until { fake.finished.isCompleted }
        phone.hungUp()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runtime.phoneHeld)
        assertEquals(0, localStarts)
        assertEquals(MODE_NORMAL, audio.radioRequest)
        assertFalse(ShadowLog.getLogsForTag("RadioTelecom").any { "ordinary call audio" in it.msg })
    }

    @Test fun aHoldWithoutAPhoneCallWaitsForAndroidToResumeIt() {
        Phone()
        val (call, runtime) = active()
        until { audio.mode == MODE_IN_COMMUNICATION }
        runBlocking { call.inactive(true) }
        // Another app's call, or a hold from a headset or car. Its mode says nothing about when it ends.
        audio.phone(MODE_IN_COMMUNICATION)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runtime.phoneHeld)
        assertEquals(0, fake.disconnects)
        runBlocking { call.inactive(false) }
        assertFalse(runtime.phoneHeld)
        assertEquals(0, localStarts)
    }

    @Test fun aCallStartedDuringAPhoneCallStaysOutOfTelecom() {
        audio.phone(MODE_IN_CALL)
        lookup.complete("test")
        controller = Robolectric.buildService(CallService::class.java,
            CallService.startIntent(context, "test", "Test", null)).create().startCommand(0, 1)
        until { startedHeld != null }
        assertEquals(true, startedHeld)
        assertFalse(fake.callbacks.isCompleted)
        assertEquals(1, localStarts)
        assertTrue(ShadowLog.getLogsForTag("RadioCallService").any {
            it.msg == "telecom: not tried (a phone call is under way); using ordinary call audio" })
    }

    @Test fun oldEndAndHoldCannotAffectAReplacementOrReleaseItsInstallGuard() {
        val old = start()
        fake.admit.complete(Unit)
        lookup.complete("test")
        until { startedHeld != null }
        val first = checkNotNull(Calls.current.value)
        val ended = ReflectionHelpers.getField<() -> Unit>(first, "onEnded")
        Thread { ended() }.apply { start(); join() }
        val next = FakeTelecom()
        CallService.telecomRegistrar = { next }
        try {
            val service = controller!!.get()
            service.onStartCommand(CallService.startIntent(context, "next", "Next", "fixture"), 0, 2)
            until { next.callbacks.isCompleted && fake.finished.isCompleted }
            assertNull(Calls.current.value)
            runBlocking { old.inactive(true); old.disconnected() }
            val reserved = Calls.reserveInstall()
            if (reserved) Calls.releaseInstall()
            assertFalse(reserved)
            next.admit.complete(Unit)
            until { Calls.current.value != null }
            val second = checkNotNull(Calls.current.value)
            assertEquals("next", second.state.value.botId)
            assertFalse(second.phoneHeld)
            runBlocking { next.callbacks.await().inactive(true); old.inactive(false) }
            assertTrue(second.phoneHeld)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertEquals(1, fake.disconnects)
            assertEquals(0, localStarts)
        } finally {
            next.admit.complete(Unit)
            next.finished.complete(Unit)
        }
    }

    @Test fun mergedManifestHasNoAdditionalBluetoothAccessOrLegacyComponents() {
        val info = context.packageManager.getPackageInfo(context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS)
        assertFalse(Manifest.permission.BLUETOOTH_CONNECT in info.requestedPermissions.orEmpty())
        assertFalse(info.services.orEmpty().any { it.name.startsWith("androidx.core.telecom.") })
        assertFalse(info.receivers.orEmpty().any { it.name.startsWith("androidx.core.telecom.") })
    }
}
