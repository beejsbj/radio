package dev.burooj.cockpitradio.calling

import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import dev.burooj.cockpitradio.call.CallSettings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T-313: exercise both output choices during a runtime correction. Audio devices, recognition,
 * playback and the backend are synthetic. Physical duck latency and echo still need the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CorrectionRoutesTest {
    @Test fun `the speaker keeps the first word`() = correctOn(TYPE_BUILTIN_SPEAKER)
    @Test fun `the Bluetooth headset keeps the first word`() = correctOn(TYPE_BLUETOOTH_SCO)

    private fun correctOn(output: Int) {
        CallRuntimeHarness().use { call ->
            val devices = FakeCallAudio()
            if (output == TYPE_BLUETOOTH_SCO) devices.connect(CallOutput(3, output))
            val audio = CallAudio(devices) { held ->
                if (held) call.runtime.holdBegan() else call.runtime.resumeAfterHold()
            }
            audio.start()
            try {
                call.start(settings = CallSettings(handsFree = true, cues = false))
                call.voice.holdPlayback = true
                call.says("what about Monday")
                call.waitFor("the first turn") { call.backend.voiceTurns.isNotEmpty() }
                val sent = call.backend.voiceTurns.single().third
                call.backend.turnStarted("otto", "t1", sent)
                call.backend.botSays("otto", "m1", "Monday is sunny.", turnId = "t1")
                call.backend.turnCompleted("otto", "t1")
                val reply = call.saidLine("Monday is sunny.")
                call.waitFor("playback began") { call.voice.playingId == reply.utteranceId }

                assertEquals(output, devices.routed?.type)
                call.says("stop, don't send that email")
                call.waitFor("the correction arrived and playback stopped") {
                    call.backend.voiceTurns.size >= 2 && call.voice.playingId == null
                }
                assertEquals(1, call.voice.ducks.get())
                assertEquals(0, call.voice.unducks.get())
                assertEquals(output, devices.routed?.type)
                assertEquals(listOf("what about Monday", "don't send that email"), call.backend.voiceTurns.map { it.second })
            } finally {
                audio.stop()
            }
        }
    }
}
