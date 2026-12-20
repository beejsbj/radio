package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.SseParser
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.RunEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plugin's recorded reply stream, as the call engine sees it. */
class RunEventsTest {
    @Test fun aBadRunIdCannotCancelAMessageWithdrawal() {
        val deleted = ContractCodec.decodeEvent(
            """{"seq":3,"bot":"otto","type":"message.deleted","data":{"turn_id":false,"message_id":"withdrawn"}}""",
        )
        assertEquals(RunEvent.MessageDeleted("otto", "withdrawn"), deleted.toRunEvent())
    }

    @Test fun aLiveConversationCopyCannotBecomeABotResultEvenWithARunId() {
        val copy = ConversationEvent.BotText(2, "otto", "msg", "a", "Done!", true, kind = "live_voice")
        assertEquals(RunEvent.BotMessage("otto", null, "msg", "", true), copy.toRunEvent())
        assertEquals(null, copy.copy(complete = false).toRunEvent())
        assertEquals(null, copy.copy(kind = "text", messageId = " ").toRunEvent())
    }

    @Test fun blankRunIdsAreNotEvidenceForTheCall() {
        for (id in listOf("", " \t")) {
            assertEquals(RunEvent.ReplayGap("otto"), ConversationEvent.TurnStarted(1, "otto", id, "job").toRunEvent())
            assertEquals(null, ConversationEvent.BotText(2, "otto", "msg", id, "Other answer", true).toRunEvent())
            assertEquals(RunEvent.ReplayGap("otto"), ConversationEvent.TurnCompleted(3, "otto", id, "success", clientMessageId = "job").toRunEvent())
        }
    }

    @Test fun toolProgressRequiresATurnAndDisclosesNeitherLabelNorToolId() {
        val started = ConversationEvent.ToolStarted(1, "otto", "private-id", "run", "is reading private-fixture")
        val ended = ConversationEvent.ToolCompleted(2, "otto", "private-id", "run")
        assertEquals(RunEvent.Tool("otto", "run", "", false), started.toRunEvent())
        assertEquals(RunEvent.Tool("otto", "run", "", true), ended.toRunEvent())
        assertEquals(null, started.copy(turnId = null).toRunEvent())
        assertEquals(null, ended.copy(turnId = "").toRunEvent())
    }

    @Test fun onlyMatchingToolProgressExtendsTheLiveHandOffWithoutNamingTheTool() {
        val engine = CallEngine("fixture")
        fun stream(at: Long, event: ConversationEvent) =
            event.toRunEvent()?.let { engine.handle(CallEvent.Run(at, it)) }.orEmpty()
        fun reports(at: Long) = engine.handle(CallEvent.Tick(at)).filterIsInstance<CallAction.PassContextToLiveVoice>()

        engine.handle(CallEvent.CallStarted(0, CallBot("otto", "Otto"), CallMode.Live, CallSettings(handsFree = false)))
        engine.handle(CallEvent.TalkPressed(100))
        engine.handle(CallEvent.SpeechSegment(500, 200, 400, "Otto, add milk to my list"))
        engine.handle(CallEvent.TalkReleased(600))
        val job = engine.handle(CallEvent.EndOfTurn(700)).filterIsInstance<CallAction.StartHandOff>().single()
        stream(800, ConversationEvent.TurnStarted(1, "otto", "run", job.clientTurnId))
        engine.handle(CallEvent.LiveVoice(900, LiveVoiceEvent.Speaking(true)))
        engine.handle(CallEvent.LiveVoice(950, LiveVoiceEvent.Said("Checking.")))
        engine.handle(CallEvent.LiveVoice(1_000, LiveVoiceEvent.Speaking(false)))

        val started = ConversationEvent.ToolStarted(2, "otto", "private-id", "run", "private-label")
        assertEquals(null, started.copy(turnId = null).toRunEvent())
        assertEquals(RunEvent.Tool("otto", "run", "", false), started.toRunEvent())
        assertEquals(listOf(CallAction.PassContextToLiveVoice("Otto is working.", spoken = false)),
            stream(100_000, started))
        assertTrue(reports(190_000).isEmpty())
        val finished = ConversationEvent.ToolCompleted(3, "otto", "private-id", "run")
        assertEquals(null, finished.copy(turnId = "").toRunEvent())
        assertEquals(RunEvent.Tool("otto", "run", "", true), finished.toRunEvent())
        assertTrue(stream(200_000, finished).isEmpty())
        assertTrue(reports(300_000).isEmpty())
        assertTrue(stream(310_000, started.copy(seq = 4, turnId = "other")).isEmpty())
        assertTrue(stream(320_000, started.copy(seq = 5, botId = "rose")).isEmpty())
        val warning = reports(381_000).single()
        assertTrue(warning.spoken && "check before repeating" in warning.text)
    }

    @Test fun `a recorded reply becomes a started turn, the growing message and its completion`() {
        val run = SseParser.parseAll(Fixtures.read("stream-otto-reply.sse"))
            .map { ContractCodec.decodeEvent(it.data) }
            .mapNotNull { it.toRunEvent() }

        val started = run.first() as RunEvent.TurnStarted
        assertEquals("c1", started.clientTurnId)
        val messages = run.filterIsInstance<RunEvent.BotMessage>()
        assertEquals(listOf(false, false, false, true), messages.map { it.complete })
        assertEquals("Hi there, Burooj!", messages.last().text)
        assertEquals(setOf(started.turnId), messages.map { it.turnId }.toSet())
        val completed = run.last() as RunEvent.TurnCompleted
        assertEquals(started.turnId to "success", completed.turnId to completed.outcome)
    }

    @Test fun `a stream that reopens after a backend restart tells the engine the turn was lost`() {
        assertEquals(RunEvent.BackendRestarted("otto"), ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true).toRunEvent())
        assertEquals(null, ConversationEvent.StreamOpened(41, "otto", "e1", restarted = false).toRunEvent())
    }
}
