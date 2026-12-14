package dev.burooj.cockpitradio.calling

import android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import android.media.AudioManager.MODE_IN_CALL
import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.media.AudioManager.MODE_NORMAL
import android.media.AudioManager.MODE_RINGTONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * T-273: a call's audio runs in communication mode, routed like a call (a headset when there is one,
 * else the loudspeaker), is taken back after a phone call, and is restored when the call ends.
 */
class CallAudioTest {
    /** The slice of AudioManager a call uses, held in memory. Mode changes are reported as Android does. */
    private class FakeAudio : CallAudioDevices {
        val modeWatchers = mutableListOf<(Int) -> Unit>()
        val outputWatchers = mutableListOf<() -> Unit>()
        var routed: CallOutput? = null
        var outputs = listOf(CallOutput(1, TYPE_BUILTIN_EARPIECE), CallOutput(2, TYPE_BUILTIN_SPEAKER))
        override var mode: Int = MODE_NORMAL
            set(value) { field = value; modeWatchers.toList().forEach { it(value) } }
        override val communicationDevices get() = outputs
        override fun route(to: CallOutput): Boolean = (to in outputs).also { if (it) routed = to }
        override fun clearRoute() { routed = null }
        override fun watchMode(listener: (Int) -> Unit) = AutoCloseable { modeWatchers -= listener }.also { modeWatchers += listener }
        override fun watchOutputs(listener: () -> Unit) = AutoCloseable { outputWatchers -= listener }.also { outputWatchers += listener }

        /** Something outside Radio (Telephony) changes the mode. */
        fun phone(mode: Int) { this.mode = mode }
        fun connect(output: CallOutput) { outputs = outputs + output; outputWatchers.toList().forEach { it() } }
        fun disconnect(output: CallOutput) {
            outputs = outputs - output
            if (routed == output) routed = null
            outputWatchers.toList().forEach { it() }
        }
    }

    private val audio = FakeAudio()
    private val holds = mutableListOf<Boolean>()
    private val call = CallAudio(audio) { holds += it }

    @Test fun `a call runs in communication mode, on the loudspeaker when nothing is connected`() {
        call.start()

        assertEquals(MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(TYPE_BUILTIN_SPEAKER, audio.routed?.type)
    }

    @Test fun `a connected headset takes the call, Bluetooth first`() {
        audio.outputs += listOf(CallOutput(3, TYPE_WIRED_HEADSET), CallOutput(4, TYPE_BLUETOOTH_SCO))

        call.start()

        assertEquals(TYPE_BLUETOOTH_SCO, audio.routed?.type)
    }

    @Test fun `a headset connected or gone mid-call moves the call to it and back`() {
        call.start()
        val buds = CallOutput(5, TYPE_BLE_HEADSET)

        audio.connect(buds)
        assertEquals(buds, audio.routed)

        audio.disconnect(buds)
        assertEquals(TYPE_BUILTIN_SPEAKER, audio.routed?.type)
    }

    @Test fun `the end of the call gives the audio back as it was`() {
        call.start()

        call.stop()

        assertEquals(MODE_NORMAL, audio.mode)
        assertNull(audio.routed)
        assertEquals("nothing left listening", 0, audio.modeWatchers.size + audio.outputWatchers.size)
    }

    @Test fun `a phone call ringing holds the Radio call, and its end takes the audio back`() {
        call.start()

        audio.phone(MODE_RINGTONE)
        audio.phone(MODE_IN_CALL)
        assertEquals("held once", listOf(true), holds)

        audio.phone(MODE_NORMAL)

        assertEquals(listOf(true, false), holds)
        assertEquals("communication mode again", MODE_IN_COMMUNICATION, audio.mode)
        assertEquals(TYPE_BUILTIN_SPEAKER, audio.routed?.type)
    }

    @Test fun `a ringing call turned down resumes the Radio call too`() {
        call.start()

        audio.phone(MODE_RINGTONE)
        audio.phone(MODE_NORMAL)

        assertEquals(listOf(true, false), holds)
        assertEquals(MODE_IN_COMMUNICATION, audio.mode)
    }

    @Test fun `Radio's own communication mode is not a hold`() {
        call.start()
        audio.mode = MODE_IN_COMMUNICATION

        assertEquals(emptyList<Boolean>(), holds)
    }

    @Test fun `a headset connected while on hold waits for the phone call to end`() {
        call.start()
        audio.phone(MODE_IN_CALL)
        audio.routed = null
        val buds = CallOutput(5, TYPE_BLE_HEADSET)

        audio.connect(buds)
        assertNull("the phone call's audio is not Radio's to move", audio.routed)

        audio.phone(MODE_NORMAL)
        assertEquals(buds, audio.routed)
    }

    @Test fun `a call ending during a phone call leaves the phone call's mode alone`() {
        call.start()
        audio.phone(MODE_IN_CALL)

        call.stop()

        assertEquals(MODE_IN_CALL, audio.mode)
    }

    @Test fun `stopping twice, or before starting, is harmless`() {
        call.stop()
        call.start()
        call.stop()
        call.stop()

        assertEquals(MODE_NORMAL, audio.mode)
    }
}
