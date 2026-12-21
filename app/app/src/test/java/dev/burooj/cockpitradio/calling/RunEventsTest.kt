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
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.TurnStopOutcome
import kotlinx.coroutines.test.runTest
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
        assertEquals(started.clientTurnId, completed.clientTurnId)
        assertEquals(started.turnId to "success", completed.turnId to completed.outcome)
    }

    @Test fun completionBeforeStartReportsOnlyItsResultAndReleasesTheOtherCard() = correction(confirmed = true)
    @Test fun aProvisionalCompletionCannotCertifyTheCorrectedJob() = correction(confirmed = null)

    @Test fun onlyConfirmedFailuresAndStopsAreDefinitive() {
        for (outcome in listOf("cancelled", "interrupted", "failure"))
            for (confirmed in listOf(true, false, null)) correction(confirmed, outcome)
    }

    @Test fun anUnrelatedWakeCannotBecomeTheResultInEitherOrder() {
        correction(false, stopFirst = true)
        correction(false, stopFirst = false)
    }

    @Test fun aStopWithoutAStreamFinishCannotQuoteTheWake() = correction(false, stopFirst = true, lost = true)

    @Test fun aReplayGapCanHideAWithdrawalWhileTheStopWaitsForAttribution() {
        correction(true, stopFirst = true)
        correction(true, stopFirst = true, gap = "rose")
        correction(true, stopFirst = true, gap = "otto")
        correction(true, stopFirst = true, gap = "otto", restart = true)
        correction(true, gap = "otto") // the reply is still waiting for a start
    }

    @Test fun aConfirmedFinishCannotChooseBetweenConflictingDrafts() {
        for (stopFirst in listOf(true, false, null)) correction(true, stopFirst = stopFirst, conflict = true)
    }

    @Test fun aWithdrawalDuringHoldDropsOnlyTheQuoteAndKeepsTheTimerSeparate() {
        correction(true, stopFirst = true, held = true)
        correction(true, stopFirst = true, held = true, gap = "otto")
        correction(true, stopFirst = true, held = true, gap = "rose")
    }

    @Test fun completeReplayOfANewEpochCannotRestoreAnOldQuoteDuringHold() {
        correction(true, stopFirst = true, held = true, restart = true, gap = "otto", completeReplay = true)
        correction(true, stopFirst = true, held = true, restart = true, gap = "rose", completeReplay = true)
    }

    private enum class HeldFinish { Replay, Rival, OtherBot, Contradiction }

    @Test fun onlyACompetingFinishForThisBotDisputesTheHeldReport() {
        for (finish in HeldFinish.entries) correction(true, stopFirst = true, held = true, heldFinish = finish)
        for (finish in listOf(HeldFinish.Contradiction, HeldFinish.Rival))
            correction(true, "cancelled", stopFirst = true, held = true, heldFinish = finish)
    }

    private fun correction(
        confirmed: Boolean?, outcome: String = "success", stopFirst: Boolean? = null, lost: Boolean = false,
        gap: String? = null, restart: Boolean = false, conflict: Boolean = false, held: Boolean = false,
        completeReplay: Boolean = false, heldFinish: HeldFinish? = null,
    ) = runTest {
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
        suspend fun wire(at: Long, type: String, data: String, bot: String = "otto", seq: Long = at) {
            val json = """{"v":0,"seq":$seq,"bot":"$bot","type":"$type","data":$data}"""
            post(CallEvent.Run(at, checkNotNull(ContractCodec.decodeEvent(json).toRunEvent())))
        }
        suspend fun play(at: Long, speech: CallAction.Speak) {
            assertTrue(speech.beginPlayback())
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
        val started = stopFirst != null
        if (started) wire(4_600, "turn.started", """{"turn_id":"email","client_message_id":"$email"}""")
        say(5_000, "Otto, actually, email Alex the report instead")
        val choices = """[{"choice":"once"},{"choice":"deny"}]"""
        wire(6_100, "approval.requested", """{"turn_id":"email","approval_id":"old","command":"mail Sam","choices":$choices}""")
        suspend fun timer(at: Long) = wire(at, "approval.requested",
            """{"turn_id":"timer","approval_id":"keep","command":"set timer","choices":$choices}""")
        if (!started) timer(6_200)
        val words = if (started && confirmed != true) "Unrelated notice." else "Sent to Sam."
        wire(6_300, "message.completed", """{"turn_id":"email","message_id":"result","text":"$words"}""")
        // The adapter can flush an older open message after finalizing a newer one.
        if (conflict) wire(6_350, "message.completed",
            """{"turn_id":"email","message_id":"older","text":"I didn't send it."}""")
        // Matching ids on another bot cannot settle Otto's run.
        wire(6_400, "turn.completed", """{"turn_id":"email","client_message_id":"$email","outcome":"failure"}""", bot = "rose")
        assertTrue(actions.none { it is CallAction.Speak })

        // A v0 reply boundary can end the wait without proving that the work succeeded.
        val evidence = if (confirmed == null) "" else ""","outcome_confirmed":$confirmed"""
        suspend fun finished(at: Long) = post(CallEvent.TurnStopped(at, "otto", "email", TurnStopOutcome.AlreadyFinished))
        if (stopFirst == true) {
            finished(6_450)
            assertTrue(actions.none { it is CallAction.Speak })
        }
        suspend fun reopen(at: Long, bot: String) {
            val opened = ConversationEvent.StreamOpened(at, bot, "e2", restarted = restart, replayGap = !completeReplay)
            post(CallEvent.Run(at, checkNotNull(opened.toRunEvent())))
        }
        if (held) post(CallEvent.PhoneHold(6_475, true))
        else if (gap != null) reopen(6_475, gap)
        fun finishData(client: String, status: String = outcome) =
            """{"turn_id":"email","client_message_id":"$client","outcome":"$status"$evidence}"""
        if (!lost) wire(6_500, "turn.completed", finishData(email))
        val deleted = held && gap == null && heldFinish == null
        if (held) {
            when (heldFinish) {
                HeldFinish.Contradiction -> wire(6_525, "turn.completed",
                    finishData(email, if (outcome == "success") "cancelled" else "success"))
                HeldFinish.Replay -> wire(6_525, "turn.completed", finishData(email), seq = 6_500)
                HeldFinish.Rival -> wire(6_525, "turn.completed", finishData("other"))
                HeldFinish.OtherBot -> wire(6_525, "turn.completed", finishData("other"), bot = "rose")
                null -> if (gap != null) reopen(6_525, gap)
                    else wire(6_525, "message.deleted", """{"turn_id":"email","message_id":"result"}""")
            }
            assertTrue(actions.none { it is CallAction.Speak })
            post(CallEvent.PhoneHold(6_550, false))
        }
        if (stopFirst == false) finished(6_550)
        if (lost) {
            assertTrue(CallAction.ScheduleTick(9_450) in actions)
            post(CallEvent.Tick(9_449))
            assertTrue(actions.none { it is CallAction.Speak })
            post(CallEvent.Tick(9_450))
        }
        val result = actions.filterIsInstance<CallAction.Speak>().single()
        val disputed = lost || deleted || gap == "otto" || conflict ||
            heldFinish == HeldFinish.Rival || heldFinish == HeldFinish.Contradiction
        val expected = when {
            // A competing owner leaves even the identity of the finished job uncertain.
            heldFinish == HeldFinish.Rival -> "I couldn't stop that one, so it may still go through."
            disputed -> "The original run finished. I can't tell which changes took effect."
            confirmed != true -> "I can't confirm what happened to the original job."
            outcome == "success" -> "The original run finished. It reported, Sent to Sam."
            outcome == "failure" -> "That run failed. I can't tell what it already did."
            else -> "Stopped that one. Anything already done stays done."
        }
        if (heldFinish == HeldFinish.Rival) {
            assertEquals("$expected I didn't send the change. Check first, then ask Otto again.", result.text)
        } else {
            assertTrue(result.text, result.text.startsWith(expected))
            if (held) assertTrue("I didn't send the change." in result.text)
        }
        if (confirmed != true || outcome != "success" || disputed) assertTrue(words !in result.text)
        assertTrue("I didn't send it." !in result.text)
        val delay = if (lost) 3_000L else 0L
        if (stopFirst == true && confirmed == true && outcome == "success" && !held && !disputed)
            assertEquals("$expected I didn't send the change. Check first. To send the change, say my name and, I checked, use my correction.", result.text)
        if (started) timer(6_600 + delay)
        // A timer approval arriving before first audio retracts a reuse invitation.
        // The runtime can start only the replacement, never the withdrawn utterance.
        val report = actions.filterIsInstance<CallAction.Speak>().last()
        if ("use my correction" in result.text) {
            assertTrue(started)
            assertTrue(!result.beginPlayback())
            assertEquals("$expected I didn't send the change. Check first, then ask Otto again.", report.text)
        } else assertEquals(result, report)
        play(6_800 + delay, report)
        if (!started) wire(11_900, "turn.started", """{"turn_id":"email","client_message_id":"$email"}""")
        val card = actions.filterIsInstance<CallAction.Speak>().last()
        assertEquals("Otto wants to run set timer. Yes or no?", card.text)
        play(12_100 + delay, card)
        assertTrue(actions.none { it is CallAction.AnswerApproval })
        say(18_000 + delay, "yes")
        assertEquals(listOf(CallAction.AnswerApproval("otto", "keep", true)), actions.filterIsInstance<CallAction.AnswerApproval>())
        assertEquals(sent, actions.filterIsInstance<CallAction.SendVoiceTurn>())
        val stops = actions.filterIsInstance<CallAction.StopBotTurn>().map { it.turnId }
        assertEquals(if (started) listOf("email") else emptyList<String>(), stops)
        assertTrue(actions.filterIsInstance<CallAction.Speak>().none { "Unrelated notice." in it.text })
    }

    @Test fun `a stream that reopens after a backend restart tells the engine the turn was lost`() {
        assertEquals(RunEvent.BackendRestarted("otto"), ConversationEvent.StreamOpened(0, "otto", "e2", restarted = true).toRunEvent())
        assertEquals(null, ConversationEvent.StreamOpened(41, "otto", "e1", restarted = false).toRunEvent())
    }
}
