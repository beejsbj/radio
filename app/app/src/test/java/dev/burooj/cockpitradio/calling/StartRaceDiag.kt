package dev.burooj.cockpitradio.calling

import android.media.AudioManager.MODE_IN_COMMUNICATION
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** [DIAG-t285] throwaway: counts how a start looks when startCommand returns, immediate-throw lookup vs gated. Always fails so the CI report carries the counts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartRaceDiag {
    @Test fun `counts`() {
        val out = StringBuilder("[DIAG-t285] cores=${Runtime.getRuntime().availableProcessors()}\n")
        for (gated in listOf(false, true)) {
            var inComm = 0; var givenBack = 0; var neverStarted = 0
            repeat(200) {
                Calls.starting(false); Calls.ended()
                val audio = FakeCallAudio()
                val gate = CompletableDeferred<String>()
                CallService.callAudioDevices = { audio }
                CallService.voiceLookup = if (gated) { _, _, _ -> gate.await() } else { _, _, _ -> throw IllegalStateException("the lookup broke") }
                val controller = Robolectric.buildService(CallService::class.java, CallService.startIntent(RuntimeEnvironment.getApplication(), "otto", "Otto", null))
                    .create().startCommand(0, 1)
                when {
                    audio.mode == MODE_IN_COMMUNICATION -> inComm++
                    shadowOf(controller.get()).isStoppedBySelf -> givenBack++
                    else -> neverStarted++
                }
                gate.completeExceptionally(IllegalStateException("the lookup broke"))
                val deadline = System.currentTimeMillis() + 5_000
                while (!shadowOf(controller.get()).isStoppedBySelf && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2)
                }
            }
            out.append("gated=$gated runs=200 inCommunication=$inComm gaveAudioBackAlready=$givenBack neverStarted=$neverStarted\n")
        }
        CallService.callAudioDevices = ::PlatformCallAudio
        CallService.voiceLookup = ::lookupVoice
        Calls.starting(false); Calls.ended()
        fail(out.toString())
    }
}
