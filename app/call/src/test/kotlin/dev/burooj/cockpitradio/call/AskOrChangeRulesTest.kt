package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** The phone's rules for "an ask or a change, or just talk?" (T-226), used when the plugin's chain can't answer. */
class AskOrChangeRulesTest {
    private fun ask(line: String) = AskOrChangeRules.isAskOrChange(line)

    @Test fun `asks and changes`() {
        for (line in listOf(
            "add buy cat food to my list",
            "Otto, add milk to the list",
            "please remind me to call mum at six",
            "can you move the dentist to thursday",
            "could you cancel tomorrow's run",
            "set a timer for ten minutes",
            "send Rose the address",
            "go ahead and book it",
            "mark the oil change as done",
        )) assertEquals(line, true, ask(line))
    }

    @Test fun `talk and questions`() {
        for (line in listOf(
            "how's it going",
            "what's on my calendar today",
            "what time is it",
            "it's raining again",
            "I think the van needs oil",
            "can you believe this traffic",
            "",
        )) assertEquals(line, false, ask(line))
    }

    @Test fun `the fallback judge answers with them when the chain can't`() {
        var answer: JudgeAnswer? = null
        val judge = FallbackJudge(chain = null)
        val block: suspend () -> JudgeAnswer = { judge.answer(JudgeQuestion.AskOrChange("add milk to the list")) }
        block.startCoroutine(Continuation(EmptyCoroutineContext) { answer = it.getOrThrow() })
        assertEquals(JudgeAnswer.AskOrChange(true), answer)
    }
}

