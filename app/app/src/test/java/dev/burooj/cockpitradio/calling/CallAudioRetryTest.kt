package dev.burooj.cockpitradio.calling

import android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
import android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import android.media.AudioManager.MODE_IN_CALL
import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.media.AudioManager.MODE_NORMAL
import android.media.AudioManager.MODE_RINGTONE
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

/** A listed headset can refuse routing. Advance only the main looper, never a real audio device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class CallAudioRetryTest {
    private val audio = FakeCallAudio()
    private val attempts = mutableListOf<CallOutput>()
    private val holds = mutableListOf<Boolean>()
    private val buds = CallOutput(3, TYPE_BLUETOOTH_SCO)
    private var refusals = 0
    private var modeBeforeCallback: Int? = null
    private var failRoute = false
    private var failList = false
    private val call = CallAudio(object : CallAudioDevices by audio {
        override var mode: Int
            get() = modeBeforeCallback ?: audio.mode
            set(value) { audio.mode = value }

        override val communicationDevices: List<CallOutput>
            get() = if (failList) throw SecurityException("Device list unavailable") else audio.outputs

        override fun route(to: CallOutput): Boolean {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            attempts += to
            if (failRoute) throw IllegalStateException("Route unavailable")
            if (refusals > 0) {
                refusals--
                return false
            }
            return audio.route(to)
        }
    }) { holds += it }

    private fun advance(ms: Long = 5_000) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun refuseConnection(count: Int = 1) {
        call.start()
        attempts.clear()
        refusals = count
        audio.connect(buds)
        assertEquals(listOf(buds), attempts)
        assertEquals(TYPE_BUILTIN_SPEAKER, audio.routed?.type)
    }

    @After fun stop() = call.stop()

    @Test fun refusedHeadsetGetsOneDelayedRetryOnTheMainThread() {
        refuseConnection()
        advance(249)
        assertEquals(listOf(buds), attempts)
        advance(1)
        assertEquals(buds, audio.routed)
        advance()
        assertEquals(listOf(buds, buds), attempts)
        assertEquals(MODE_IN_COMMUNICATION, audio.mode)
        assertTrue(holds.isEmpty())
    }

    @Test fun aPermanentRefusalStopsAfterOneRetryWithoutTryingTheSpeaker() {
        refuseConnection(count = 10)
        advance()
        assertEquals(listOf(buds, buds), attempts)
        assertEquals(TYPE_BUILTIN_SPEAKER, audio.routed?.type)
    }

    @Test fun anInitiallyRefusedBleHeadsetCannotBeRetriedAfterEnd() {
        val ble = CallOutput(4, TYPE_BLE_HEADSET)
        audio.outputs += ble
        refusals = 1
        call.start()
        assertEquals(listOf(ble), attempts)
        call.stop()
        advance()
        assertEquals(listOf(ble), attempts)
        assertNull(audio.routed)
        assertEquals(MODE_NORMAL, audio.mode)
    }

    @Test fun successAndSpeakerRefusalsHaveNoTimer() {
        call.start()
        audio.connect(buds)
        advance()
        assertEquals(listOf(TYPE_BUILTIN_SPEAKER, TYPE_BLUETOOTH_SCO), attempts.map { it.type })
        refusals = 10
        attempts.clear()
        audio.disconnect(buds)
        advance()
        audio.connect(CallOutput(4, TYPE_BLE_SPEAKER))
        advance()
        assertEquals(listOf(TYPE_BUILTIN_SPEAKER, TYPE_BLE_SPEAKER), attempts.map { it.type })
    }

    @Test fun anotherOutputEventReplacesEvenAnIdenticalPendingChoice() {
        refuseConnection(count = 2)
        advance(125)
        audio.connect(CallOutput(4, TYPE_WIRED_HEADSET))
        advance(125)
        assertEquals(listOf(buds, buds), attempts)
        advance(125)
        assertEquals(listOf(buds, buds, buds), attempts)
        assertEquals(buds, audio.routed)
    }

    @Test fun aChangedPreferenceWithoutItsCallbackCancelsTheRetry() {
        refuseConnection()
        audio.outputs += CallOutput(4, TYPE_BLE_HEADSET)
        advance()
        assertEquals(listOf(buds), attempts)
    }

    @Test fun androidCanAlreadyBeInAPhoneCallBeforeTheModeCallbackArrives() {
        refuseConnection()
        modeBeforeCallback = MODE_IN_CALL
        advance()
        assertEquals(listOf(buds), attempts)
        assertTrue(holds.isEmpty())
    }

    @Test fun aPhoneHoldCancelsTheRetryAndReturnCanRecoverAFreshRefusal() {
        refuseConnection()
        audio.phone(MODE_RINGTONE)
        audio.phone(MODE_IN_CALL)
        advance()
        assertEquals(listOf(buds), attempts)
        refusals = 1
        audio.phone(MODE_NORMAL)
        assertEquals(listOf(true, false), holds)
        assertEquals(listOf(buds, buds), attempts)
        advance()
        assertEquals(listOf(buds, buds, buds), attempts)
        assertEquals(buds, audio.routed)
    }

    @Test fun endAndRestartRetireBothTheTimerAndTheOldWatchers() {
        refuseConnection()
        call.stop()
        assertNull(audio.routed)
        call.start()
        attempts.clear()
        audio.everOutputWatchers.first()()
        audio.everModeWatchers.first()(MODE_RINGTONE)
        advance()
        assertTrue(attempts.isEmpty())
        assertTrue(holds.isEmpty())
        assertEquals(buds, audio.routed)
    }

    @Test fun holdDispatchErrorsAreNotRouteRefusals() {
        val problem = IllegalStateException("Synthetic hold failure")
        val listener = CallAudio(audio) { throw problem }
        listener.start()
        try {
            assertSame(problem, assertThrows(IllegalStateException::class.java) { audio.phone(MODE_IN_CALL) })
            assertSame(problem, assertThrows(IllegalStateException::class.java) { audio.phone(MODE_NORMAL) })
        } finally {
            listener.stop()
        }
    }

    @Test fun aFailingRetryStopsWithoutClosingTheCallOrLosingDeviceEvents() {
        refuseConnection()
        failRoute = true
        advance()
        assertEquals(listOf(buds, buds), attempts)
        failRoute = false
        failList = true
        audio.connect(CallOutput(4, TYPE_WIRED_HEADSET))
        failList = false
        audio.outputWatchers.single()()
        assertEquals(buds, audio.routed)
        assertEquals(MODE_IN_COMMUNICATION, audio.mode)
    }

    @Test fun losingTheDeviceListDuringRecoveryDoesNotStrandTheCallOnHold() {
        refuseConnection()
        failList = true
        advance()
        assertEquals(listOf(buds), attempts)
        audio.phone(MODE_IN_CALL)
        audio.phone(MODE_NORMAL)
        assertEquals(listOf(true, false), holds)
        failList = false
        audio.outputWatchers.single()()
        assertEquals(buds, audio.routed)
    }
}
