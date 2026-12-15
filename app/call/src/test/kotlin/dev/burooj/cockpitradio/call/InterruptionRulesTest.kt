package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** T-217: the phone's own answer to "was that 'stop'?", used when the judge chain can't. */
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

    @Test fun `anything else, a backchannel too, leaves the reply playing`() {
        // Provisional (T-217): a sentence of his that starts some other way is lost, as before barge-in.
        for (said in listOf("mm-hm", "Uh-huh.", "yeah yeah", "and in other news tonight", "the stopwatch is broken",
            "what about the weekend", "yeah I think that's right actually", "don't stop", "No, don't stop"))
            assertEquals(said, JudgeAnswer.Interruption.PlaysOn, rules(said))
    }

    @Test fun `the reply's own words heard back are told by being a run of them`() {
        val reply = "Monday is sunny and warm, Tuesday brings light rain in the afternoon."
        assertTrue(InterruptionRules.echoOf("light rain in the afternoon", reply))
        assertTrue(InterruptionRules.echoOf("Monday is sunny", reply))
        assertFalse("out of order", InterruptionRules.echoOf("rain light", reply))
        assertFalse("a word the reply never said", InterruptionRules.echoOf("light rain tomorrow", reply))
        assertFalse(InterruptionRules.echoOf("", reply))
    }

    // Round 2 (PR #42).

    @Test fun `a stop said with the usual tails leaves nothing to send`() {
        for (said in listOf("hold on a second", "stop talking", "wait wait wait", "stop it", "Hold on, hold on", "hold on a sec",
            "wait a moment", "stop, please", "hang on one sec", "never mind that", "stop it now")) {
            assertEquals(said, JudgeAnswer.Interruption.Stop, rules(said))
            assertEquals(said, "", InterruptionRules.withoutStop(said))
        }
        assertEquals("a tail word that starts his own words stays", "that's wrong", InterruptionRules.withoutStop("wait, that's wrong"))
        assertEquals("only filler after the stop is nothing", "", InterruptionRules.withoutStop("stop, um"))
    }

    @Test fun `a stop after the common lead-ins still cuts`() {
        for (said in listOf("please stop", "um, stop", "uh wait", "hey wait", "sorry, wait", "actually wait", "no no no no stop",
            "Radio, stop", "hold-on", "never-mind", "pause", "hold up"))
            assertEquals(said, JudgeAnswer.Interruption.Stop, rules(said))
    }

    @Test fun `words said to the room are not stop words`() {
        for (said in listOf("cancel that order", "quiet, the baby's asleep", "enough about the weather", "shush"))
            assertNotEquals(said, JudgeAnswer.Interruption.Stop, rules(said))
    }

    @Test fun `the reply's words misheard are still its echo, a bare stop never is`() {
        val backwards = "Sorry, I had that backwards. No, wait, Tuesday is dry, and the rain comes on Wednesday afternoon instead of Tuesday."
        assertTrue("one word misheard", InterruptionRules.echoOf("no wait tuesday is try", backwards))
        assertTrue(InterruptionRules.echoOf("wait for it to finnish", "Please wait for it to finish, it takes a minute."))
        assertFalse("his bare stop, though the reply said it", InterruptionRules.echoOf("wait", "Wait a moment while I check."))
        assertFalse(InterruptionRules.echoOf("stop", "Do you want me to stop the music or keep going?"))
        assertFalse(InterruptionRules.echoOf("hold on a second", "Hold on a second, let me check."))
        assertFalse("his own request, with a word or two of the reply's",
            InterruptionRules.echoOf("stop, what about tuesday's rain", backwards))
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
        assertEquals(JudgeAnswer.Interruption.PlaysOn, FallbackJudge(null).now(JudgeQuestion.Interruption("mm-hm")))
        assertEquals("a bot's name before the stop", JudgeAnswer.Interruption.Stop,
            FallbackJudge(null).now(JudgeQuestion.Interruption("Otto, stop", names = listOf("Otto"))))
        assertEquals(listOf("IllegalStateException"), reasons)
    }
}
