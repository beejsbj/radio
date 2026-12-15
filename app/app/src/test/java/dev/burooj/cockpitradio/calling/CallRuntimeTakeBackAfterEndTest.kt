package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-354 (#54, round 2; Sonnet's N3): the End path of a whole [CallRuntime], on [CallRuntimeHarness]. The engine's watch is
 * pinned by its timeline tests; these pin what the runtime does around it once the call has ended:
 *  - events and the judge's question still reach the watch (the scope routing in `serially` and `AskJudge`);
 *  - the stream is followed on from the call's cursor, so an id that comes after the end still gets its stop;
 *  - once the watch is done, nothing it started is kept (`closeAfterEndFollows`, the line `ended && !engine.watching`).
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class CallRuntimeTakeBackAfterEndTest {
    private val call = CallRuntimeHarness()
    private val verdict = CompletableDeferred<JudgeAnswer>()
    private val judge = Judge { verdict.await() }
    private val print = OwnVoiceProfile("redimnet2-b6", 2, listOf(0.6f, 0.8f), enrolledAt = 1L, speechSeconds = 30f)
    private val forTheRoom = JudgeAnswer.Addressed(null, toABot = false)
    private val forOtto = JudgeAnswer.Addressed("otto", toABot = true)

    @After fun tearDown() = call.close()

    /** A line goes to Otto at once, its verdict not in; then the call ends. Returns the line's client id. */
    private fun sentThenEnded(startedBeforeTheEnd: Boolean): String {
        call.start(judge = judge, ownVoice = print)
        call.says("honey, can you grab the door")
        call.waitFor("the line reaches Otto") { call.backend.voiceTurns.toList().isNotEmpty() }
        val client = call.backend.voiceTurns.toList().last().third
        if (startedBeforeTheEnd) call.backend.turnStarted("otto", "t1", client)
        // Let the engine hear the start before the end, so the cursor the follow resumes from is past it.
        Thread.sleep(300)
        call.runtime.end()
        call.waitFor("the call has ended") { call.runtime.state.value.phase == CallPhase.Ended }
        return client
    }

    @Test fun `a verdict that comes after the end stops the turn, and the watch's work is gone when it is done`() {
        sentThenEnded(startedBeforeTheEnd = true)
        call.waitFor("the end asked the judge again and is waiting") { call.runtime.afterEndWork() > 0 }

        runBlocking { verdict.complete(forTheRoom) }

        call.waitFor("the run is stopped by its id") { call.backend.turnStops.toList() == listOf("otto" to "t1") }
        call.waitFor("nothing of the watch is kept") { call.runtime.afterEndWork() == 0 }
    }

    @Test fun `a turn whose id comes after the end is followed on and stopped, the verdict being for the room`() {
        sentThenEnded(startedBeforeTheEnd = false)
        runBlocking { verdict.complete(forTheRoom) }
        // Give the verdict time to be applied: with no id yet, nothing can be stopped.
        Thread.sleep(300)
        assertEquals("no id yet, no stop", emptyList<Pair<String, String>>(), call.backend.turnStops.toList())

        val client = call.backend.voiceTurns.toList().last().third
        call.backend.turnStarted("otto", "t1", client)

        call.waitFor("the id came through the after-end follow, and the run is stopped") {
            call.backend.turnStops.toList() == listOf("otto" to "t1")
        }
        call.waitFor("nothing of the watch is kept") { call.runtime.afterEndWork() == 0 }
    }

    @Test fun `a verdict that says the line was for Otto stops nothing, and nothing of the watch is kept`() {
        sentThenEnded(startedBeforeTheEnd = true)
        runBlocking { verdict.complete(forOtto) }

        call.waitFor("nothing of the watch is kept") { call.runtime.afterEndWork() == 0 }
        assertTrue(call.backend.turnStops.toList().isEmpty())
    }
}
