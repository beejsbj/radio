package dev.burooj.cockpitradio.calling

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Looper
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallException
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.CallVoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
    private var deviceRequests = 0

    @Before fun setup() {
        Calls.ended()
        Calls.startAbandoned()
        CallService.telecomRegistrar = { fake }
        CallService.callAudioDevices = { deviceRequests++; audio }
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        CallService.startRuntime = { startedHeld = it.phoneHeld }
    }

    @After fun teardown() {
        controller?.destroy()
        fake.admit.complete(Unit)
        fake.finished.complete(Unit)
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
        assertEquals(0, deviceRequests)
    }

    @Test fun addCallThrowStartsLocalAudioImmediatelyEvenBeforeVoiceLookup() {
        start()
        fake.admit.completeExceptionally(IllegalStateException("refused"))
        until { audio.modeWatchers.isNotEmpty() }
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.radioRequest)
        assertEquals(1, deviceRequests)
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
        assertEquals(0, deviceRequests)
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
        assertEquals(0, deviceRequests)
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
            assertEquals(0, deviceRequests)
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
        assertEquals(0, deviceRequests)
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
        assertEquals(0, deviceRequests)
        audio.phone(AudioManager.MODE_IN_CALL)
        release.complete(CallControlResult.Success())
        until { startedHeld != null }
        assertEquals(true, startedHeld)
        runBlocking { call.inactive(false); call.disconnected() }
        assertTrue(checkNotNull(Calls.current.value).phoneHeld)
        audio.phone(AudioManager.MODE_NORMAL)
        assertFalse(checkNotNull(Calls.current.value).phoneHeld)
        assertEquals(1, deviceRequests)
    }

    @Test fun liveFocusLossDoesNotReleaseTelecomHoldOrCues() {
        val call = start()
        fake.admit.complete(Unit)
        lookup.complete("test")
        until { startedHeld != null }
        val runtime = checkNotNull(Calls.current.value)
        // Exercise the runtime's real focus listener without opening a Live connection.
        val live = ReflectionHelpers.getField<LiveSession.Listener>(runtime, "liveEvents")
        val cues = ReflectionHelpers.getField<CallVoice>(runtime, "voice").cues
        var cuts = 0
        checkNotNull(live.requestFocus({}, { cuts++ })).use {
            val manager = shadowOf(context.getSystemService(AudioManager::class.java))
            val focus = checkNotNull(manager.lastAudioFocusRequest.listener)
            runBlocking { call.inactive(true) }
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals(1, cuts)
            assertTrue(runtime.phoneHeld)
            cues.play("fixture", "synthetic-hold", System.nanoTime())
            assertTrue(ShadowLog.getLogs().any { it.msg.contains("label=synthetic-hold reason=held") })
            runBlocking { call.inactive(false) }
            assertFalse(runtime.phoneHeld)
            cues.play("fixture", "synthetic-return", System.nanoTime())
            assertTrue(ShadowLog.getLogs().any { it.msg.contains("label=synthetic-return reason=not_rendered") })
        }
        assertEquals(0, deviceRequests)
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
            assertEquals(0, deviceRequests)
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
