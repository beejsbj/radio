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
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plugin's recorded reply stream, as the call engine sees it. */
class RunEventsTest {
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
        assertEquals(started.clientTurnId, completed.clientTurnId)
        assertEquals(started.turnId to "success", completed.turnId to completed.outcome)
    }

    @Test fun completionBeforeStartReportsOnlyItsResultAndReleasesTheOtherCard() = runTest {
        val engine = CallEngine("wire")
        val otto = CallBot("otto", "Otto")
        val judge = FallbackJudge(null)
        val actions = mutableListOf<CallAction>()
        suspend fun post(event: CallEvent) {
            for (action in engine.handle(event)) {
                actions += action
                if (action is CallAction.AskJudge)
                    post(CallEvent.JudgeAnswered(event.at, action.questionId, judge.answer(action.question)))
            }
        }
        suspend fun say(at: Long, text: String) {
            post(CallEvent.SpeechStarted(at))
            post(CallEvent.TurnModelVerdict(at + 900, at + 500, complete = true))
            post(CallEvent.SpeechSegment(at + 1_050, at, at + 500, text, OwnVoice.Burooj))
        }
        suspend fun wire(at: Long, type: String, data: String, bot: String = "otto") {
            val json = """{"v":0,"seq":$at,"bot":"$bot","type":"$type","data":$data}"""
            post(CallEvent.Run(at, checkNotNull(ContractCodec.decodeEvent(json).toRunEvent())))
        }
        suspend fun play(at: Long, speech: CallAction.Speak) {
            post(CallEvent.Playback(at, speech.utteranceId, PlaybackState.Started))
            post(CallEvent.Playback(at + 5_000, speech.utteranceId, PlaybackState.Finished))
        }

        post(CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true),
            listOf(otto), ownVoice = true, startedLocked = false, protectDirect = true))
        say(1_000, "Otto, email Sam the report")
        say(3_000, "Otto, set a timer")
        val sent = actions.filterIsInstance<CallAction.SendVoiceTurn>()
        assertEquals(2, sent.size)
        val email = sent.first().clientTurnId
        wire(4_500, "turn.started", """{"turn_id":"timer","client_message_id":"${sent.last().clientTurnId}"}""")
        say(5_000, "Otto, actually, email Alex the report instead")
        val choices = """[{"choice":"once"},{"choice":"deny"}]"""
        wire(6_100, "approval.requested", """{"turn_id":"email","approval_id":"old","command":"mail Sam","choices":$choices}""")
        wire(6_200, "approval.requested", """{"turn_id":"timer","approval_id":"keep","command":"set timer","choices":$choices}""")
        wire(6_300, "message.completed", """{"turn_id":"email","message_id":"result","text":"Sent to Sam."}""")
        // Matching ids on another bot cannot settle Otto's run.
        wire(6_400, "turn.completed", """{"turn_id":"email","client_message_id":"$email","outcome":"failure"}""", bot = "rose")
        assertTrue(actions.none { it is CallAction.Speak })

        wire(6_500, "turn.completed", """{"turn_id":"email","client_message_id":"$email","outcome":"success"}""")
        val result = actions.filterIsInstance<CallAction.Speak>().single()
        assertTrue(result.text.startsWith("The original run finished. It reported, Sent to Sam."))
        play(6_800, result)
        wire(11_900, "turn.started", """{"turn_id":"email","client_message_id":"$email"}""")
        val card = actions.filterIsInstance<CallAction.Speak>().last()
        assertEquals("Otto wants to run set timer. Yes or no?", card.text)
        play(12_100, card)
        say(18_000, "yes")
        assertEquals(listOf(CallAction.AnswerApproval("otto", "keep", true)), actions.filterIsInstance<CallAction.AnswerApproval>())
        assertEquals(sent, actions.filterIsInstance<CallAction.SendVoiceTurn>())
        assertTrue(actions.none { it is CallAction.StopBotTurn })
    }

    @Test fun `a stream that reopens after a backend restart tells the engine the turn was lost`() {
        assertEquals(RunEvent.BackendRestarted("otto"), ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true).toRunEvent())
        assertEquals(null, ConversationEvent.StreamOpened(41, "otto", "e1", restarted = false).toRunEvent())
    }
}
