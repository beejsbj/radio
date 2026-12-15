package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-217's barge-in proofs need a reply to talk over without a bot run (nothing billed): a dry run's bot answers each
 * turn itself (`--es proof_reply`). Its events must be what the call engine speaks as that turn's reply.
 */
class ProofReplyTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")

    @Test fun `a proof call's own answer is spoken as the turn's reply`() {
        val engine = CallEngine("call-1")
        engine.handle(CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true), roster = listOf(otto)))
        engine.handle(CallEvent.SpeechStarted(1_000))
        engine.handle(CallEvent.SpeechSegment(2_600, startedAt = 1_000, endedAt = 2_500, transcript = "what's the weather this week"))
        val sent = engine.handle(CallEvent.TurnModelVerdict(2_700, pausedAt = 2_500, complete = true))
            .filterIsInstance<CallAction.SendVoiceTurn>().single()

        val reply = "Monday is sunny and warm, and the rest of the week stays mild and dry."
        val actions = CallRuntime.proofReplyEvents("otto", sent.clientTurnId, reply)
            .flatMap { engine.handle(CallEvent.Run(3_700, it)) }

        assertEquals(listOf(reply), actions.filterIsInstance<CallAction.Speak>().map { it.text })
    }
}
