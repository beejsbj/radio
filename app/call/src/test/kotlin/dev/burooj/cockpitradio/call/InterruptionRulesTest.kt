package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** T-217: the phone's own answer to "was that 'stop', 'mm-hm', or someone else?", used when the judge chain can't. */
class InterruptionRulesTest {
    private fun rules(said: String) = InterruptionRules.interruption(said)

    @Test fun `a stop word at the start cuts the reply`() {
        for (said in listOf("stop", "Stop.", "okay, stop", "no no wait", "hold on", "hang on a second", "wait, what about the weekend", "never mind"))
            assertEquals(said, JudgeAnswer.Interruption.Stop, rules(said))
    }

    @Test fun `what follows the stop word is his turn`() {
        assertEquals("what about the weekend", InterruptionRules.withoutStop("Wait, what about the weekend"))
        assertEquals("", InterruptionRules.withoutStop("Okay, stop."))
    }

    @Test fun `a few words that only say "go on" are a backchannel`() {
        for (said in listOf("mm-hm", "Uh-huh.", "yeah yeah", "I see", "okay", "got it"))
            assertEquals(said, JudgeAnswer.Interruption.Backchannel, rules(said))
    }

    @Test fun `anything else is taken as someone else, and the reply plays on`() {
        // Provisional (T-217): a sentence of his that starts some other way is lost, as before barge-in.
        for (said in listOf("and in other news tonight", "the stopwatch is broken", "what about the weekend", "yeah I think that's right actually"))
            assertEquals(said, JudgeAnswer.Interruption.OtherSpeaker, rules(said))
    }

    @Test fun `the reply's own words heard back are told by being a run of them`() {
        val reply = "Monday is sunny and warm, Tuesday brings light rain in the afternoon."
        assertTrue(InterruptionRules.echoOf("light rain in the afternoon", reply))
        assertTrue(InterruptionRules.echoOf("Monday is sunny", reply))
        assertFalse("out of order", InterruptionRules.echoOf("rain light", reply))
        assertFalse("a word the reply never said", InterruptionRules.echoOf("light rain tomorrow", reply))
        assertFalse(InterruptionRules.echoOf("", reply))
    }

    /** These judges never suspend: their answer is there at once. */
    private fun Judge.now(question: JudgeQuestion): JudgeAnswer {
        var result: Result<JudgeAnswer>? = null
        val block: suspend () -> JudgeAnswer = { answer(question) }
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        return result!!.getOrThrow()
    }

    @Test fun `with the chain off or failing, the judge answers by these rules`() {
        val reasons = mutableListOf<String>()
        val judge = FallbackJudge(Judge { error("no_judge") }) { reasons += it }

        assertEquals(JudgeAnswer.Interruption.Stop, judge.now(JudgeQuestion.Interruption("stop")))
        assertEquals(JudgeAnswer.Interruption.Backchannel, FallbackJudge(null).now(JudgeQuestion.Interruption("mm-hm")))
        assertEquals(listOf("IllegalStateException"), reasons)
    }
}
