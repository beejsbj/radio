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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-273: a call's audio runs in communication mode, routed like a call (a headset when there is one,
 * else the loudspeaker), is taken back after a phone call, and is restored when the call ends.
 */
class CallAudioTest {
    private val audio = FakeCallAudio()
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

    // PR #55 review (Sonnet 3, Opus 3): AudioService keeps a mode request per app. Radio's own must go even
    // while a phone call has the mode, or it stays on AudioService's stack after the call.
    @Test fun `a call ending during a phone call withdraws Radio's own request and leaves the phone call's mode alone`() {
        call.start()
        audio.phone(MODE_IN_CALL)

        call.stop()

        assertEquals("Radio's request is gone", MODE_NORMAL, audio.radioRequest)
        assertEquals("the phone call keeps its mode", MODE_IN_CALL, audio.mode)
    }

    // PR #55 review (Sonnet 2): a setup that fails after Radio claimed communication mode must give it back.
    @Test fun `a setup that fails half-way gives communication mode back`() {
        audio.failWatchingOutputs = true

        val failed = runCatching { call.start() }

        assertTrue("the failure is not hidden", failed.isFailure)
        assertEquals(MODE_NORMAL, audio.radioRequest)
        assertNull(audio.routed)
        assertEquals("nothing left listening", 0, audio.modeWatchers.size)
    }

    // PR #55 review (Sonnet 4, Opus 2): Android delivers mode and device changes as posts; one queued
    // before the call stopped still arrives after it.
    @Test fun `a phone call reported after the call stopped holds nothing`() {
        call.start()
        call.stop()

        audio.everModeWatchers.forEach { it(MODE_RINGTONE) }

        assertEquals(emptyList<Boolean>(), holds)
    }

    @Test fun `a headset reported after the call stopped is not routed to`() {
        call.start()
        call.stop()
        audio.outputs += CallOutput(5, TYPE_BLE_HEADSET)

        audio.everOutputWatchers.forEach { it() }

        assertNull(audio.routed)
        assertEquals(MODE_NORMAL, audio.radioRequest)
    }

    @Test fun `stopping twice, or before starting, is harmless`() {
        call.stop()
        call.start()
        call.stop()
        call.stop()

        assertEquals(MODE_NORMAL, audio.mode)
    }
}
