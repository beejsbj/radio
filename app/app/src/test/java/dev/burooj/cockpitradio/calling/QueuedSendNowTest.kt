package dev.burooj.cockpitradio.calling

import android.os.SystemClock
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeQuestion
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueuedSendNowTest {
    @Test fun aTapBeforeNewSpeechCannotSendAnAside() = tap(before = true)
    @Test fun aTapDuringNewSpeechStillIncludesTheQualifier() = tap(before = false)
    @Test fun delayedServiceDeliveryCannotSendAnAside() = tap(before = true, viaService = true)
    @Test fun serviceTapDuringNewSpeechStillIncludesTheQualifier() = tap(before = false, viaService = true)

    @Test fun deliveryAfterTheInterruptionStillUsesThePhysicalPress() =
        tap(before = true, viaService = true, afterVerdict = true)

    @Test fun deliveryAfterTheInterruptionStillWaitsForSpeechInProgressAtTheTap() =
        tap(before = false, viaService = true, afterVerdict = true)

    @Test fun aLateSpeechStartCannotReleaseAnUnqualifiedLookup() =
        tap(before = false, viaService = true, afterVerdict = true, delayedOnset = true)

    @Test fun aTapCannotSeparateAnAsideAcrossAnUnfinishedPause() {
        tap(before = true, complete = false)
        tap(before = true, viaService = true, complete = false)
        tap(before = true, viaService = true, afterVerdict = true, complete = false)
    }

    private fun tap(
        before: Boolean, viaService: Boolean = false, afterVerdict: Boolean = false,
        delayedOnset: Boolean = false, complete: Boolean = before,
    ) {
        CallRuntimeHarness().use { call ->
            val asked = CompletableDeferred<Unit>()
            val decide = CompletableDeferred<Unit>()
            val judge = Judge { question ->
                if (question is JudgeQuestion.Interruption) {
                    asked.complete(Unit)
                    decide.await()
                }
                FallbackJudge(null).answer(question)
            }
            call.locked.set(true)
            val origin = SystemClock.elapsedRealtime()
            val runtime = call.start(judge = judge, ownVoice = TaggedPrinter.profile)
            assertEquals("paused clock at startup", origin, SystemClock.elapsedRealtime())
            fun at(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(origin + ms - SystemClock.elapsedRealtime()))
            val bot = call.backend
            val input = call.voice.heard
            val first = "Otto, read the weekly forecast"
            val request = if (delayedOnset) "check the blue timetable" else "what about Friday"
            val next = if (delayedOnset) "only for Saturday" else if (before) "check the blue timetable" else "and Saturday"
            // A microphone frame can straddle the press. Only the callback reaches Radio.
            val onset = if (delayedOnset) 7_810L else 7_800L
            val reported = if (delayedOnset) onset + 30 else onset
            call.voice.holdPlayback = true
            call.says(first, OwnVoice.Burooj)
            call.waitFor("the first request") { bot.voiceTurns.isNotEmpty() }
            bot.turnStarted("otto", "forecast", bot.voiceTurns.single().third)
            bot.botSays("otto", "reply", "Monday will be sunny and Tuesday will be warm.", turnId = "forecast")
            bot.turnCompleted("otto", "forecast")
            call.waitFor("playback starts") { call.voice.playingId != null && runtime.state.value.phase == CallPhase.Speaking }

            at(6_000)
            input.onSpeechStarted(6_000)
            at(7_750)
            input.onTurnModel(7_200, if (complete) 0.99f else 0f)
            input.onSegment(6_000, 7_200, "Otto, stop, $request", OwnVoice.Burooj)
            call.waitFor("interruption awaiting judgment") { asked.isCompleted }

            // Only deliver Talk to the existing fake-voice runtime. Never request a service call start.
            val service = if (viaService) Robolectric.buildService(CallService::class.java).create() else null
            fun press() {
                if (viaService) CallService.talk(call.app) else runtime.talk()
            }

            fun cut() {
                at(7_850)
                decide.complete(Unit)
                call.waitFor("the judge cuts playback") { call.voice.playingId == null }
            }

            // A retired recorder's check runs on the serial queue. Returning false emits no event.
            val busy = CountDownLatch(1)
            val release = CountDownLatch(1)
            val drained = CountDownLatch(1)
            input.onInterrupted("retired recorder") { busy.countDown(); !release.await(10, SECONDS) }
            try {
                if (service != null) Calls.started(runtime)
                assertTrue(busy.await(5, SECONDS))
                at(7_770)
                if (before) press()
                at(onset)
                if (!delayedOnset) input.onSpeechStarted(reported)
                at(7_825)
                if (!before) press()
                if (delayedOnset) {
                    at(reported)
                    input.onSpeechStarted(reported)
                }
                if (service != null) {
                    val intent = checkNotNull(shadowOf(call.app).nextStartedService)
                    assertEquals(CallService.ACTION_TALK, intent.action)
                    if (afterVerdict) {
                        release.countDown()
                        cut()
                        at(7_875)
                    }
                    service.withIntent(intent).startCommand(0, 1)
                }
                input.onInterrupted("retired recorder") { drained.countDown(); false }
            } finally {
                release.countDown()
                if (service != null) {
                    Calls.ended() // onDestroy would otherwise end the harness call.
                    service.destroy()
                }
            }
            assertTrue(drained.await(5, SECONDS))
            assertTrue(runtime.state.value.gateOpen)
            if (!afterVerdict) cut()
            at(10_550)
            input.onTurnModel(10_000, 0.99f)
            input.onSegment(reported, 10_000, next, OwnVoice.Burooj)
            runtime.end()
            val uncertain = !complete && reported > if (before) 7_770L else 7_825L
            call.waitFor("deliveries and End") {
                runtime.state.value.phase == CallPhase.Ended && (uncertain || bot.voiceTurns.size >= 2)
            }
            val expected = if (uncertain) listOf(first) else listOf(first, if (before) request else "$request $next")
            assertEquals(expected, bot.delivered.map { it.text })
            assertEquals(expected, runtime.state.value.lines.filter { it.speaker == Speaker.Burooj }.map { it.text })
        }
    }
}
