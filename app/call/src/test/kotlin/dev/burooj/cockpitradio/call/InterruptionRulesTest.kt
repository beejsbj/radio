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
            "wait a moment", "stop, please", "hang on one sec", "never mind that", "stop it now",
            "stop right now", "wait a bit", "wait up", "hold on a bit", "stop that, um")) {
            assertEquals(said, JudgeAnswer.Interruption.Stop, rules(said))
            assertEquals(said, "", InterruptionRules.withoutStop(said))
        }
        assertEquals("a tail word that starts his own words stays", "that's wrong", InterruptionRules.withoutStop("wait, that's wrong"))
        // Round 3: "it", "that", "there", "now", "up" and "right now" are a tail only with nothing of his after them.
        assertEquals("that is wrong", InterruptionRules.withoutStop("wait, that is wrong"))
        assertEquals("it is Tuesday I meant", InterruptionRules.withoutStop("hold on, it is Tuesday I meant"))
        assertEquals("there is a problem", InterruptionRules.withoutStop("wait, there is a problem"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("hold on a sec, what about Friday"))
        // Round 4: a tail counts only where it ends the stretch or a clause; in his request it stays.
        assertEquals("talking about the weather", InterruptionRules.withoutStop("stop talking about the weather"))
        assertEquals("a bit slower please", InterruptionRules.withoutStop("hold on, a bit slower please"))
        assertEquals("please send it", InterruptionRules.withoutStop("stop, please send it"))
        assertEquals("read Tuesday", InterruptionRules.withoutStop("stop it, read Tuesday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("wait up, what about Friday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("hold on a sec please, what about Friday"))
        assertEquals("only filler after the stop is nothing", "", InterruptionRules.withoutStop("stop, um"))
    }

    // T-355 (CodeRabbit on #42): a second stop phrase is part of the stop only where it ends the stretch or a clause.

    @Test fun `a second stop verb that starts his request keeps it`() {
        assertEquals("stop the timer", InterruptionRules.withoutStop("wait, stop the timer"))
        assertEquals("pause the music", InterruptionRules.withoutStop("hold on, pause the music"))
        assertEquals("stop the timer", InterruptionRules.withoutStop("wait wait, stop the timer"))
        assertEquals("", InterruptionRules.withoutStop("stop, stop"))
        assertEquals("", InterruptionRules.withoutStop("wait, stop"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("stop stop, what about Friday"))
    }

    @Test fun `the same stop phrase said twice is all stop, commas or not`() {
        // PR #56 round 1: a doubled stop, the shape a recogniser most often writes without commas.
        assertEquals("what about Friday", InterruptionRules.withoutStop("stop stop what about Friday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("wait wait what about Friday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("hold on hold on what about Friday"))
        assertEquals("stop the timer", InterruptionRules.withoutStop("wait wait stop the timer"))
        assertEquals("", InterruptionRules.withoutStop("wait wait wait"))
        // Round 2 (CodeRabbit): the same phrase in another spelling is the same phrase.
        assertEquals("what about Friday", InterruptionRules.withoutStop("hold on hold-on what about Friday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("hold-on hold on what about Friday"))
        assertEquals("what about Friday", InterruptionRules.withoutStop("never mind nevermind what about Friday"))
        assertEquals("", InterruptionRules.withoutStop("hold-on hold on"))
        assertEquals("stop the timer", InterruptionRules.withoutStop("wait, stop the timer"))
        assertEquals("stop what about Friday", InterruptionRules.withoutStop("wait stop what about Friday"))
    }

    @Test fun `with no punctuation, two different stop phrases before his request keep the second (disclosed)`() {
        // PR #56 round 1: "wait stop the timer" asks to stop the timer, and without a comma the phone can't tell it from
        // "wait stop, what about Friday". The bot gets one stray stop word in front of his request.
        assertEquals("stop what about Friday", InterruptionRules.withoutStop("wait stop what about Friday"))
        assertEquals("wait what about Friday", InterruptionRules.withoutStop("stop wait what about Friday"))
    }

    @Test fun `a stretch that begins with a stop verb loses it (disclosed)`() {
        // PR #56 round 1 (Sonnet 1): the stop phrase a stretch begins with is the cut itself, so "pause the music" over a
        // reply sends "the music". Only a stop phrase after the first keeps its verb.
        assertEquals("the music", InterruptionRules.withoutStop("pause the music"))
        assertEquals("the timer", InterruptionRules.withoutStop("stop the timer"))
    }

    @Test fun `with no punctuation, a tail that starts his request stays (disclosed)`() {
        // T-355 item 11: a recogniser that leaves out commas runs the tail into his request; the stretch keeps it. The
        // bot reads "a second what about Friday" well enough, and stripping it would cut "hold on a bit slower please".
        assertEquals("a second what about Friday", InterruptionRules.withoutStop("hold on a second what about Friday"))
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

    // Round 3 (PR #42).

    @Test fun `his voice, verified, is never the reply's echo`() {
        val backwards = "Sorry, I had that backwards. No, wait, Tuesday is dry, and the rain comes on Wednesday afternoon instead of Tuesday."
        assertTrue(InterruptionRules.echoOf("no wait tuesday is try", backwards))
        assertFalse(InterruptionRules.echoOf("no wait tuesday is try", backwards, verified = true))
        assertFalse(InterruptionRules.echoOf("light rain in the afternoon", "Tuesday brings light rain in the afternoon.", verified = true))
    }

    @Test fun `unenrolled, a stretch that starts with a stop phrase is echo only if the reply says that phrase`() {
        val flight = "Should I book the flight to Boston on Friday morning for you?"
        assertFalse("the reply never says \"wait\"", InterruptionRules.echoOf("wait, book the flight to Boston on Saturday", flight))
        assertFalse(InterruptionRules.echoOf("stop, send the email to Sam about the budget", "I'll send the email to Sarah about the budget meeting now."))
        assertTrue("the reply says \"wait\", then the word after it", InterruptionRules.echoOf("wait book the flight to boston",
            "Wait, book the flight to Boston first, then the hotel."))
        val backwards = "Sorry, I had that backwards. No, wait, Tuesday is dry, and the rain comes on Wednesday afternoon instead of Tuesday."
        assertFalse("his question about it: the reply's \"wait\" is followed by another word",
            InterruptionRules.echoOf("wait, is Tuesday dry?", backwards))
        assertTrue("two words, one a letter off", InterruptionRules.echoOf("wait tuesdy", backwards))
        assertTrue(InterruptionRules.echoOf("never mind tuesdy", "Okay. Never mind, Tuesday is dry."))
        assertTrue(InterruptionRules.echoOf("no wait tuesdays", backwards))
        assertFalse("a word more than a letter off", InterruptionRules.echoOf("wait thursday", backwards))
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
