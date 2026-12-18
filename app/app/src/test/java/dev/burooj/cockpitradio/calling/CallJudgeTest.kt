package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Addressing
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.Fallback
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.JudgeQuestion
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The judge a call uses (T-215): the plugin's chain, and the phone's rules whenever it fails. */
class CallJudgeTest {
    private val bots = listOf(CallBot("otto", "Otto"), CallBot("rose", "Rose"))
    private val roseForDinner = JudgeQuestion.Addressed("Rose, what's for dinner", "otto", bots)

    /** A backend whose judge does [judge]. */
    private fun backend(judge: suspend (String, String) -> Addressing): Backend = object : Backend by FakeBackend("""{"contract":"v0","bots":[]}""", "") {
        override suspend fun judgeAddressed(transcript: String, currentBotId: String) = judge(transcript, currentBotId)
    }

    @Test fun malformedIntentFallsBackWithoutTrustingAReportedName() = runTest {
        fun judge(field: String) = callJudge(backend { _, _ ->
            ContractCodec.decodeJudgeAddressed("""{"provider":"synthetic","bot":"otto"$field}""")
        })
        val plain = JudgeQuestion.Addressed("check the blue parcel", "otto", bots)
        for (value in listOf(null, "null", "1", "{}", "[]", "\"true\"", "\"false\"")) {
            val malformed = judge(value?.let { ""","addressed_to_bot":$it""" }.orEmpty())
            assertEquals(JudgeAnswer.Addressed(null, fallback = Fallback.Failed), malformed.answer(plain))
            assertEquals(JudgeAnswer.Addressed("rose", fallback = Fallback.Failed), malformed.answer(roseForDinner))
        }
        for (flag in listOf(true, false)) {
            assertEquals(JudgeAnswer.Addressed("otto", flag), judge(""","addressed_to_bot":$flag""").answer(plain))
        }
    }

    @Test fun `the plugin's answer is the answer, however unsure`() = runTest {
        val logged = mutableListOf<String>()
        val judge = callJudge(backend { _, _ -> Addressing(true, null, 0.2, "gemini-free") }, logged::add)

        assertEquals(JudgeAnswer.Addressed(null, true), judge.answer(roseForDinner))
        assertEquals("nothing fell back", emptyList<String>(), logged)
    }

    @Test fun `with the plugin's chain off, the phone's rules decide`() = runTest {
        val logged = mutableListOf<String>()
        val judge = callJudge(backend { _, _ -> throw BackendException.NoJudge("off") }, logged::add)

        assertEquals(JudgeAnswer.Addressed("rose", fallback = Fallback.NoJudge), judge.answer(roseForDinner))
        assertEquals(listOf("judge: the phone's rules decide (JudgeOff)"), logged)
    }

    @Test fun `with the plugin unreachable, the phone's rules decide, and the line is never logged`() = runTest {
        val logged = mutableListOf<String>()
        val judge = callJudge(backend { _, _ -> throw BackendException.Unreachable(IOException("Rose, what's for dinner")) }, logged::add)

        assertEquals(JudgeAnswer.Addressed("rose", fallback = Fallback.Failed), judge.answer(roseForDinner))
        assertTrue(logged.none { "dinner" in it })
    }

    @Test fun `when every provider failed, the phone's rules decide as the chain on and failing, and the next line asks again`() = runTest {
        var asked = 0
        val judge = callJudge(backend { _, _ -> asked++; throw BackendException.JudgeFailed("every provider failed") })

        // judge_failed comes only from a chain that is on, so it is told apart from an unreachable plugin (#48 round 2).
        repeat(2) { assertEquals(JudgeAnswer.Addressed("rose", fallback = Fallback.ChainFailed), judge.answer(roseForDinner)) }

        assertEquals("a chain that failed this time may answer next time (T-312)", 2, asked)
    }

    @Test fun `once the backend says it has no judge, the call stops asking it`() = runTest {
        var asked = 0
        val judge = callJudge(backend { _, _ -> asked++; throw BackendException.NoJudge("off") })

        repeat(3) { assertEquals(JudgeAnswer.Addressed("rose", fallback = Fallback.NoJudge), judge.answer(roseForDinner)) }

        assertEquals("one round trip learns the chain is off; the rest of the call uses the rules at once", 1, asked)
    }

    @Test fun `an unreachable plugin is asked again on the next line`() = runTest {
        var asked = 0
        val judge = callJudge(backend { _, _ -> asked++; throw BackendException.Unreachable(IOException("down")) })

        repeat(2) { judge.answer(roseForDinner) }

        assertEquals("unreachable may be brief, unlike a chain that is off", 2, asked)
    }

    @Test fun `a backend with no judge at all leaves it to the phone's rules`() = runTest {
        val judge = callJudge(FakeBackend("""{"contract":"v0","bots":[]}""", ""))

        assertEquals("rose", (judge.answer(roseForDinner) as JudgeAnswer.Addressed).botId)
        assertEquals(null, (judge.answer(JudgeQuestion.Addressed("tell Rose's sister I'm late", "otto", bots)) as JudgeAnswer.Addressed).botId)
    }
}
