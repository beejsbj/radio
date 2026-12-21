package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.EndReason
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveVoiceEvent
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-356. Drive the runtime's actual send and stream adapters through the engine, with a lost 202. */
class HandOffSendTest {
    private val backend = FakeBackend("""{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}""", null)
    private val engine = CallEngine("call")
    private val actions = mutableListOf<CallAction>()
    private var now = 0L
    private val sends get() = actions.filterIsInstance<CallAction.StartHandOff>()
    private val spoken get() = actions.filterIsInstance<CallAction.PassContextToLiveVoice>().filter { it.spoken }.map {
        val reading = requireNotNull(it.pendingResult).reading
        assertEquals(reading, it.text)
        reading
    }
    private val first get() = sends.first().clientTurnId
    private val marked get() = actions.filter {
        (it is CallAction.Speak && it.verifiedResult) ||
            (it is CallAction.PassContextToLiveVoice && it.pendingResult?.verifiedResult == true)
    }

    init {
        step(CallEvent.CallStarted(now, CallBot("otto", "Otto"), CallMode.Live))
        ask("milk")
    }

    private fun step(event: CallEvent) { actions += engine.handle(event) }

    private fun ask(item: String, name: String = "Otto", text: String = "$name, add $item to the list") {
        step(CallEvent.TalkPressed(++now))
        val from = now
        now += 1_000
        step(CallEvent.TalkReleased(now))
        val to = now
        step(CallEvent.SpeechSegment(++now, from, to, text))
        step(CallEvent.EndOfTurn(++now))
        if (name == "Rose" && actions.none { it is CallAction.SwitchBot }) {
            val question = actions.filterIsInstance<CallAction.AskJudge>().single()
            step(CallEvent.JudgeAnswered(++now, question.questionId, JudgeAnswer.Addressed("rose")))
        }
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Passing it on.")))
    }

    private fun send() = runBlocking { CallRuntime.sendHandOff(backend, sends.single()) {} }
    private fun report(event: RunEvent?) { if (event != null) step(CallEvent.Run(++now, event)) }
    private fun stream(event: ConversationEvent) = report(requireNotNull(event.toRunEvent()))
    private fun start(id: String = "a", bot: String = "otto", client: String = first) =
        stream(ConversationEvent.TurnStarted(1, bot, id, client))
    private fun message(text: String, bot: String = "otto", id: String = "a") =
        stream(ConversationEvent.BotText(2, bot, "message", id, text, complete = true))
    private fun finish(
        outcome: String = "success", bot: String = "otto", id: String = "a", client: String? = null, seq: Long = 3,
    ) = stream(ConversationEvent.TurnCompleted(seq, bot, id, outcome, clientMessageId = client, verifiedResultSeq = 2))

    private fun loseResponse(): RunEvent? {
        backend.dropNextResponse = true
        val result = send()
        assertEquals(listOf(first), backend.delivered.map { it.clientMessageId })
        assertTrue("no retry even under the same id", backend.voiceTurns.isEmpty())
        return result
    }

    @Test fun firstDropBeforeAnEventRecoversTheOnlyJob() = firstDrop("0")
    @Test fun firstDropSkipsTheOldMessageAndApproval() = firstDrop("102")
    @Test fun firstDropWithoutABaselineCannotRiskAPost() = firstDrop(null)

    @Test fun unreadableFirstFrameCannotAdmitAPost() = firstDrop(null, damaged = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun firstDrop(baseline: String?, damaged: Boolean = false) = runTest {
        if (baseline == "102") {
            backend.userEcho("otto", "old", "Earlier message")
            backend.approvalRequested("otto", "old", "earlier command")
        }
        // Read the real opening headers. Hold the connection until the POST returns, then
        // drop it before even the echo arrives. Only an explicit cursor replays the result.
        val opening = MockWebServer().use { server ->
            server.start()
            val response = MockResponse.Builder().addHeader("X-Cockpit-Epoch", "fixture")
            if (baseline != null) response.addHeader("X-Cockpit-After", baseline)
            val frame = if (damaged) "id: 900\nevent: message.completed\ndata: {broken\n\n" else ""
            server.enqueue(response.body(": cockpit contract v0\n\n$frame").build())
            HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" }).events("otto").toList()
        }
        val drop = CompletableDeferred<Unit>()
        val gateway = object : Backend by backend {
            override fun events(botId: String, after: StreamCursor?) =
                if (after != null) backend.events(botId, after) else flow {
                    for (event in opening) emit(event)
                    drop.await()
                }
        }
        val seen = mutableListOf<ConversationEvent>()
        val follower = BotStreamFollower(gateway, "otto", { false }, {}, {
            seen += it
            report(it.toRunEvent())
        }, {}, { error(it) })
        backgroundScope.launch { follower.run() }
        testScheduler.runCurrent()
        report(follower.sendHandOff(sends.single()))
        if (baseline == null) {
            if (damaged) assertEquals(ConversationEvent.Unknown(0, "otto", "unreadable"), seen.last())
            assertNull(follower.cursor)
            assertTrue(backend.delivered.isEmpty())
            return@runTest
        }
        drop.complete(Unit)
        testScheduler.runCurrent()
        backend.turnStarted("otto", clientMessageId = first)
        backend.botSays("otto", "m", "Added milk.")
        backend.turnCompleted("otto", verifyLast = true)
        testScheduler.advanceTimeBy(1_001)
        assertEquals(listOf("Otto says: Added milk."), spoken)
        assertEquals(listOf(first), backend.voiceTurns.map { it.third })
        assertEquals(listOf(StreamCursor("fixture", baseline.toLong())), backend.streamRequests)
        assertTrue(seen.none { it is ConversationEvent.ApprovalRequested })
        assertEquals(listOf(first), seen.filterIsInstance<ConversationEvent.UserMessage>().map { it.clientMessageId })
    }

    // Rose finishes inside the POST.
    @Test fun switchedBotCannotFinishBeforeItsStreamOpens() = switchedBot(opens = true)
    @Test fun switchedBotWithoutAStreamReceivesNothingEvenIfItOpensLate() = switchedBot(opens = false)

    @Test fun switchedBotWaitsForReconnectionAfterADropBeforeTheFirstEvent() = switchedBot(opens = true, drop = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun switchedBot(opens: Boolean, drop: Boolean = false) = runTest {
        step(CallEvent.Roster(++now, listOf(CallBot("otto", "Otto"), CallBot("rose", "Rose"))))
        ask("eggs", "Rose")
        assertEquals("rose", actions.filterIsInstance<CallAction.SwitchBot>().single().bot.id)
        val eggs = sends.last()
        ask("bread", "Rose")
        assertEquals(listOf("otto", "rose"), sends.map { it.bot.id })

        val open = CompletableDeferred<Unit>()
        val replies = Channel<ConversationEvent>(Channel.UNLIMITED)
        val delivered = mutableListOf<String>()
        var subscribed = false
        var firstConnection = true
        val fast = object : Backend by backend {
            override fun events(botId: String, after: StreamCursor?) = flow {
                assertEquals("rose", botId)
                if (drop && !firstConnection) assertEquals(StreamCursor("e1", 0), after) else assertNull(after)
                if (drop && firstConnection) {
                    firstConnection = false
                    emit(ConversationEvent.StreamOpened(0, botId, "e1", false))
                    return@flow
                }
                open.await()
                subscribed = true
                emit(ConversationEvent.StreamOpened(0, botId, "e1", false))
                for (event in replies) emit(event)
            }

            override suspend fun sendHandOff(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                delivered += clientMessageId
                if (subscribed) {
                    replies.send(ConversationEvent.TurnStarted(1, botId, "a", clientMessageId))
                    replies.send(ConversationEvent.BotText(2, botId, "m", "a", "Added eggs.", true))
                    replies.send(ConversationEvent.TurnCompleted(3, botId, "a", "success", clientMessageId = clientMessageId, verifiedResultSeq = 2))
                }
                return SendReceipt(botId, clientMessageId, clientMessageId)
            }
        }
        val rose = BotStreamFollower(fast, "rose", { false }, {}, { report(it.toRunEvent()) }, {}, { error(it) })
        val follower = launch { rose.run() }
        testScheduler.runCurrent()
        val receipt = async { rose.sendHandOff(eggs) }
        testScheduler.advanceTimeBy(if (opens) 1_500L else 6_000L)
        open.complete(Unit)
        report(receipt.await())
        testScheduler.runCurrent()
        follower.cancel()
        assertEquals(if (opens) listOf(eggs.clientTurnId) else emptyList(), delivered)
        val expected = if (opens) "Rose says: Added eggs."
            else "Rose didn't accept that job. It didn't start."
        assertEquals(listOf(expected), spoken)
        assertEquals(listOf(eggs.text, "Rose, add bread to the list"), sends.drop(1).map { it.text })
    }

    @Test fun delayedStartAndCompletionReleaseOnlyTheNextAsk() {
        report(loseResponse())
        ask("eggs")
        assertEquals(1, sends.size)
        start()
        message("Added milk.")
        assertEquals(emptyList<String>(), spoken)
        finish()
        assertEquals(listOf("Otto says: Added milk."), spoken)
        assertEquals(listOf("Otto, add milk to the list", "Otto, add eggs to the list"), sends.map { it.text })
    }

    @Test fun realFailureAfterTheLostResponseWinsOverAnEarlierMessage() {
        val lost = loseResponse()
        start()
        message("Added milk.")
        report(lost)
        assertEquals(emptyList<String>(), spoken)
        finish("failure")
        assertTrue(spoken.single().contains("check before repeating"))
    }

    @Test fun aFailedRunCannotInviteASecondWrite() = checkUnknownEffect("failure")
    @Test fun aCancelledRunCannotInviteASecondWrite() = checkUnknownEffect("cancelled")

    private fun wireCompletion(fields: String, client: String = first, id: String = "a") = stream(ContractCodec.decodeEvent(
        """{"type":"turn.completed","bot":"otto","seq":9,"data":{"turn_id":"$id","client_message_id":"$client",$fields}}""",
    ))

    private fun delete(id: String = "message", bot: String = "otto") {
        val event = ContractCodec.decodeEvent(
            """{"type":"message.deleted","seq":3,"bot":"$bot","data":{"message_id":"$id","turn_id":"a"}}""",
        )
        report(event.toRunEvent())
    }

    @Test fun deletedAnswerInLiveIsNeverReported() = deletedAnswer(direct = false)
    @Test fun deletedAnswerInDirectIsNeverReported() = deletedAnswer(direct = true)
    @Test fun deletedEarlyAnswerStaysWithdrawnAcrossReplay() = deletedAnswer(direct = false, early = true)
    @Test fun deletedAnswerWhileHeldDoesNotEscapeAtThePause() = deletedAnswer(direct = false, held = true)
    @Test fun deletedAnswerCanBeReplacedInLive() = deletedAnswer(direct = false, replace = true)
    @Test fun deletedAnswerCanBeReplacedInDirect() = deletedAnswer(direct = true, replace = true)

    private fun deletedAnswer(direct: Boolean, early: Boolean = false, held: Boolean = false, replace: Boolean = false) {
        report(send())
        if (!early) start()
        message("Withdrawn.")
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        if (held) {
            step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Speaking(true)))
            finish()
        }
        delete()
        if (replace) stream(ConversationEvent.BotText(4, "otto", "new", "a", "Replacement.", complete = true))
        message("Withdrawn.") // a replay cannot revive a deletion or displace the replacement
        if (early) start()
        if (!held) wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":4""")
        else {
            assertTrue(spoken.isEmpty())
            step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Speaking(false)))
            step(CallEvent.Tick(++now))
        }
        val result = if (direct) actions.filterIsInstance<CallAction.Speak>().map { it.text } else spoken
        assertTrue(result.toString(), result.single().contains(if (replace) "Replacement." else "check before repeating", true))
        step(CallEvent.EndRequested(++now))
        assertTrue(actions.none { "Withdrawn." in it.toString() })
        assertEquals(1, sends.size)
    }

    @Test fun unrelatedDeletionInLivePreservesTheAnswer() = unrelatedDeletion(false)
    @Test fun unrelatedDeletionInDirectPreservesTheAnswer() = unrelatedDeletion(true)

    private fun unrelatedDeletion(direct: Boolean) {
        report(send())
        start()
        message("Kept.")
        delete(bot = "rose")
        delete(id = "other")
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        finish()
        val result = if (direct) actions.filterIsInstance<CallAction.Speak>().map { it.text } else spoken
        assertTrue(result.single().contains("Kept."))
    }

    @Test fun provisionalOutcomeCannotCertifyOpenTextOrAllowARepeat() =
        checkUnknownEffect { wireCompletion(""""verified_result_seq":2,"outcome":"success","outcome_confirmed":false""") }

    @Test fun legacyOutcomeCannotCertifyAHandOff() = checkUnknownEffect { wireCompletion(""""verified_result_seq":2,"outcome":"success"""") }
    @Test fun missingOutcomeCannotCertifyAHandOff() = checkUnknownEffect { wireCompletion(""""verified_result_seq":2,"outcome_confirmed":true""") }
    @Test fun malformedOutcomeMarkerCannotCertifyAHandOff() =
        checkUnknownEffect { wireCompletion(""""verified_result_seq":2,"outcome":"success","outcome_confirmed":"true"""") }

    @Test fun replayAfterEvictionCannotCertifyTheSurvivingMessage() = replay("gap", 1)
    @Test fun replayFromZeroCannotCertifyASuffixAfterFallback() = replay("gap", 0, direct = true)
    @Test fun anOlderServerCannotProveTheReplayIsComplete() = replay(null, 1)
    @Test fun completeReplayFromZeroCanStillReportOnce() = replay("complete", 0)
    @Test fun completeReplayCanStillRecoverInDirect() = replay("complete", 1, direct = true)

    @Test fun restartCannotCertifyASuffix() = replay("gap", 7, restart = true)
    @Test fun restartCannotCertifyASuffixInDirect() = replay("gap", 7, direct = true, restart = true)
    @Test fun restartWithoutProofCannotCertifyAnUnboundRun() = replay(null, 7, restart = true)
    @Test fun restartCannotJoinAnOldSendToAnAnswerWithoutAFreshStart() = replay("complete", 7, restart = true)
    @Test fun restartWithACompleteNewRunCanReportAfterAWarning() =
        replay("complete", 7, restart = true, freshStart = true)
    @Test fun restartWithACompleteNewRunCanReportOnceTheDirectWarningFinishes() =
        replay("complete", 7, direct = true, restart = true, freshStart = true)
    @Test fun restartWithAStartButMissingEvidenceStillCannotReport() =
        replay("gap", 7, restart = true, freshStart = true)
    @Test fun anotherRestartWhileOpeningTheReplayCannotCertifyARun() =
        replay("complete", 7, restart = true, freshStart = true, epoch = "next")
    @Test fun unreadableReplacementCannotCertifyTheDraft() = replay("complete", 1, damage = "message.completed")
    @Test fun unreadableCompetingAnswerCannotCertifyTheDraftInDirect() =
        replay("complete", 0, direct = true, damage = "message.completed")
    @Test fun unreadableMessageIdCannotCertifyTheDraft() = replay("complete", 1, damage = "id")
    @Test fun anUnreadableFrameCannotCertifyTheDraft() = replay("complete", 1, damage = "frame")
    @Test fun unreadableWithdrawalCannotCertifyTheDraft() = replay("complete", 1, damage = "message.deleted")

    @Test fun unreadableWithdrawalWithoutACursorStillBreaksEvidence() = replay("complete", 1, damage = "cursor")
    @Test fun unreadableCorrectionWithoutACursorStillBreaksEvidenceInDirect() =
        replay("complete", 1, direct = true, damage = "cursor")

    @Test fun aWithdrawalWithoutDataStillBreaksEvidence() = replay("complete", 1, damage = "empty")
    @Test fun aCorrectionWithoutDataStillBreaksEvidenceInDirect() = replay("complete", 1, direct = true, damage = "empty")

    @Test fun aDraftCannotBorrowTheCorrectionsCursor() = revisionReplay(damaged = true)
    @Test fun aDraftCannotBorrowTheCorrectionsCursorInDirect() = revisionReplay(damaged = true, direct = true)
    @Test fun intactPositionsReadOnlyTheVerifiedCorrection() = revisionReplay(damaged = false)

    private fun revisionReplay(damaged: Boolean, direct: Boolean = false) {
        start()
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        MockWebServer().use { server ->
            server.start()
            fun response(body: String) = MockResponse.Builder().addHeader("X-Cockpit-Epoch", "e")
                .addHeader("X-Cockpit-Replay", "complete").body(body).build()
            fun words(id: Int, seq: Int, text: String) = "id: $id\nevent: message.completed\ndata: " +
                """{"type":"message.completed","seq":$seq,"bot":"otto","data":{"message_id":"m","turn_id":"a","text":"$text"}}""" + "\n\n"
            server.enqueue(response(words(2, if (damaged) 3 else 2, "Added milk.")))
            val client = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" })
            var cursor = 1L
            fun follow() = runBlocking {
                client.events("otto", StreamCursor("e", cursor)).collect { event ->
                    if (event.seq > 0) cursor = event.seq
                    report(event.toRunEvent())
                }
            }
            follow()
            assertEquals(if (damaged) 1L else 2L, cursor)
            val finish = "id: 4\nevent: turn.completed\ndata: " +
                """{"seq":4,"type":"turn.completed","bot":"otto","data":{"turn_id":"a","client_message_id":"$first","outcome":"success","outcome_confirmed":true,"verified_result_seq":3}}""" + "\n\n"
            server.enqueue(response(words(3, 3, "Rejected.") + finish))
            follow()
            server.takeRequest()
            assertTrue(server.takeRequest().target.endsWith(if (damaged) "?after=1" else "?after=2"))
        }
        val line = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        if (damaged) assertTrue(line, "check before repeating" in line) else assertEquals("Otto says: Rejected.", line)
        assertEquals(if (damaged) 0 else 1, marked.size)
        assertEquals(1, sends.size)
    }

    @Test fun aBooleanTypeCannotHideANamedWithdrawal() = replay("complete", 1, damage = "type")
    @Test fun aContradictoryTypeCannotHideANamedWithdrawalInDirect() =
        replay("complete", 1, direct = true, damage = "type")
    @Test fun aFutureEventDoesNotBreakAnIntactReplay() = replay("complete", 1, damage = "future")

    private fun replay(
        header: String?, after: Long, direct: Boolean = false, restart: Boolean = false,
        freshStart: Boolean = false, epoch: String = "e", damage: String? = null,
    ) {
        report(if (restart) loseResponse() else send())
        if (after > 0 && !restart) start()
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        // A two-event replay can lose the conflicting final answer before this older draft flushes.
        MockWebServer().use { server ->
            server.start()
            if (restart) server.enqueue(MockResponse.Builder().addHeader("X-Cockpit-Epoch", "e")
                .addHeader("X-Cockpit-Replay", "complete").build())
            val response = MockResponse.Builder().addHeader("X-Cockpit-Epoch", epoch)
            if (header != null) response.addHeader("X-Cockpit-Replay", header)
            fun frame(seq: Int, type: String, fields: String) =
                "id: $seq\nevent: $type\ndata: " +
                    """{"type":"$type","bot":"otto","seq":$seq,"data":{"turn_id":"a",$fields}}""" + "\n\n"
            val started = if (freshStart) frame(2, "turn.started", """"client_message_id":"$first"""") else ""
            val words = frame(3, "message.completed", """"message_id":"draft","text":"Added milk.","role":"assistant"""")
            val correction = when (damage) {
                "message.completed" -> frame(4, damage, """"message_id":"${if (direct) "other" else "draft"}","text":false""")
                "id" -> frame(4, "message.completed", """"message_id":17,"text":"Correction."""")
                "empty" -> "id: 4\nevent: message.${if (direct) "completed" else "deleted"}\n\n"
                "cursor" -> "id: bad\nevent: message.${if (direct) "completed" else "deleted"}\ndata: {broken\n\n"
                "type" -> frame(4, "message.deleted", """"message_id":"draft"""")
                    .replace("\"type\":\"message.deleted\"", if (direct) "\"type\":\"status\"" else "\"type\":false")
                "future" -> frame(4, "future.notice", """"name":"unrelated"""")
                "frame" -> "id: 4\nevent: message.deleted\ndata: {broken\n\n"
                "message.deleted" -> frame(4, damage, """"message_id":null""")
                else -> ""
            }
            val end = frame(5, "turn.completed", """"client_message_id":"$first","outcome":"success","outcome_confirmed":true,"verified_result_seq":3""")
            server.enqueue(response.body(started + words + ": heartbeat\n\n" + correction + end).build())
            val client = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" })
            runBlocking {
                client.events("otto", StreamCursor(if (restart) "old" else "e", after)).collect { report(it.toRunEvent()) }
            }
            assertEquals(if (restart) 2 else 1, server.requestCount)
            assertTrue(server.takeRequest().target.endsWith("?after=$after"))
            if (restart) assertTrue(server.takeRequest().target.endsWith("?after=0"))
        }
        if (direct && restart) {
            // Release the speaker. A premature assertion would miss a stale result parked behind this warning.
            val warning = actions.filterIsInstance<CallAction.Speak>().single()
            assertTrue(warning.text, "check before repeating" in warning.text)
            step(CallEvent.Playback(++now, warning.utteranceId, PlaybackState.Started))
            step(CallEvent.Playback(++now, warning.utteranceId, PlaybackState.Finished))
            step(CallEvent.Tick(++now))
        }
        val complete = header == "complete" && epoch == "e" && (!restart || freshStart) && (damage == null || damage == "future")
        assertEquals(if (complete) 1 else 0, marked.size)
        val lines = if (direct) actions.filterIsInstance<CallAction.Speak>().map { it.text } else spoken
        assertEquals(if (restart && complete) 2 else 1, lines.size)
        if (restart || !complete) assertTrue(lines.first(), "check before repeating" in lines.first())
        if (complete) assertTrue(lines.last(), "Added milk." in lines.last())
        assertEquals(1, sends.size)
    }

    @Test fun deletingOnlyTheLatestReplyCannotHideTheOtherSurvivor() = competingAfterDeletion(false)
    @Test fun deletingAnEarlyReplyCannotHideAConflictOnFallback() = competingAfterDeletion(true)

    private fun competingAfterDeletion(direct: Boolean) {
        report(send())
        if (!direct) start()
        message("I couldn't add milk.")
        stream(ConversationEvent.BotText(3, "otto", "removed", "a", "Retracted.", complete = true))
        delete("removed")
        stream(ConversationEvent.BotText(5, "otto", "third", "a", "Added milk.", complete = true))
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":5""")
        assertTrue(marked.isEmpty())
        val line = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(line, "check before repeating" in line)
        assertEquals(1, sends.size)
    }

    @Test fun competingMessagesHaveNoReliableLastAnswer() = competingReplies(false)
    @Test fun competingMessagesAtAMissedStartStayUnconfirmedInDirect() = competingReplies(true)

    private fun competingReplies(fallback: Boolean) {
        report(send())
        if (!fallback) start()
        // B finalized first. A remained open until the run ended, so it completes last.
        message("I couldn't add milk.")
        stream(ConversationEvent.BotText(3, "otto", "older", "a", "Added milk.", complete = true))
        if (fallback) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":3""")
        assertTrue(marked.isEmpty())
        val warning = if (fallback) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue("check before repeating" in warning)
        assertTrue(actions.filterIsInstance<CallAction.AppendTranscript>().none { it.line.text == "Added milk." })
    }

    @Test fun blankCorrectionClearsTheEarlierReport() = clearedReport(false)
    @Test fun aClearedEarlyReportCannotEarnTheSoundOnFallback() = clearedReport(true)

    private fun clearedReport(fallback: Boolean) {
        report(send())
        if (!fallback) start()
        message("Added milk.")
        message("   ")
        if (fallback) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":2""")
        message("Added milk.") // stale replay after the corrected message was cleared
        assertTrue(marked.isEmpty())
        assertTrue(actions.filterIsInstance<CallAction.AppendTranscript>().none { it.line.text == "Added milk." })
    }

    @Test fun unboundEditCannotCertifyTheDraft() = editedReport("null", direct = false)
    @Test fun missingOwnerCannotCertifyTheEarlyDraftInDirect() = editedReport(null, direct = true)
    @Test fun reassignedEditCannotCertifyTheDraft() = editedReport("\"b\"", direct = false)
    @Test fun reassignedEditCannotCertifyTheEarlyDraftInDirect() = editedReport("\"b\"", direct = true)
    @Test fun aBoundEditCanStillBeReadInDirect() = editedReport("\"a\"", direct = true)

    private fun editedReport(owner: String?, direct: Boolean) {
        report(send())
        if (!direct) start()
        message("Added milk.")
        val binding = owner?.let { """"turn_id":$it,""" }.orEmpty()
        report(ContractCodec.decodeEvent(
            """{"type":"message.completed","seq":3,"bot":"otto","data":{${binding}"message_id":"message","text":"Could not add milk."}}""",
        ).toRunEvent())
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        val bound = owner == "\"a\""
        // Try the previously certified draft when an edit loses ownership.
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":${if (bound) 3 else 2}""")
        assertEquals(if (bound) 1 else 0, marked.size)
        val result = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(result, (if (bound) "Could not add milk." else "check before repeating") in result)
        assertEquals(1, sends.size)
    }

    @Test fun aConflictingOwnerCannotBeRepairedByAnotherMessageOrReplay() {
        start()
        message("Added milk.")
        message("Other run.", id = "b")
        message("Added milk.")
        stream(ConversationEvent.BotText(5, "otto", "new", "a", "Added milk.", true))
        finish()
        assertTrue(marked.isEmpty())
        assertTrue("check before repeating" in spoken.single())
    }

    @Test fun aConversationCopyCannotLeaveAnOlderDraftQueuedForPlayback() = revokeQueuedReport {
        stream(ConversationEvent.BotText(4, "otto", "message", "a", "Never mind.", true, kind = "live_voice"))
    }

    @Test fun aConflictingStartRevokesAnUnclaimedReading() = revokeQueuedReport { start(client = "other") }

    @Test fun aDisputedReadingCannotStartAgainInDirectAfterSynthesisFails() =
        revokeQueuedReport(claimed = true) { start(client = "other") }

    @Test fun aWithdrawnReadingCannotStartAgainInDirectAfterSynthesisFails() =
        revokeQueuedReport(claimed = true) { delete() }

    @Test fun aDisputeBeforeDirectStartsKeepsTheRepeatGuard() = directReading(dispute = true)
    @Test fun aWithdrawalDuringDirectPlaybackKeepsTheRepeatGuard() = directReading(deleteDuring = true)
    @Test fun anUndisputedDirectReadingAllowsAFreshRequest() = directReading()

    @Test fun aFailedReplayDuringDirectPlaybackKeepsTheRepeatGuard() = directReading(failedReplay = true)

    private fun directReading(dispute: Boolean = false, deleteDuring: Boolean = false, failedReplay: Boolean = false) {
        start()
        message("Added milk.")
        if (!deleteDuring) finish()
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        if (deleteDuring) finish() // This report went straight to Direct.
        val reading = actions.filterIsInstance<CallAction.Speak>().single { it.verifiedResult }
        if (dispute) start(client = "other")
        step(CallEvent.Playback(++now, reading.utteranceId, PlaybackState.Started))
        if (deleteDuring) delete()
        if (failedReplay) failedFinish()
        val revoked = dispute || deleteDuring || failedReplay
        assertEquals(revoked, CallAction.StopPlayback() in actions)
        step(CallEvent.Playback(++now, reading.utteranceId, PlaybackState.Finished))
        ask("milk")
        assertEquals(1, sends.size)
        assertEquals(if (revoked) 0 else 1, actions.count { it is CallAction.SendVoiceTurn })
    }

    @Test fun speechBeforeTheFirstDirectFramePostponesTheChime() = speechDuringRecovery()
    @Test fun aPostponedDirectReportCanStillBeWithdrawn() = speechDuringRecovery(withdraw = true)
    @Test fun speechAfterFirstFrameAdmissionStillDucks() = speechDuringRecovery(audible = true)

    private fun speechDuringRecovery(withdraw: Boolean = false, audible: Boolean = false) {
        start()
        message("Added milk.")
        finish()
        step(CallEvent.SettingsChanged(++now, CallSettings(handsFree = true)))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        fun reports() = actions.filterIsInstance<CallAction.Speak>().filter { it.verifiedResult }
        val original = reports().single()
        // The player can have admitted the first frame with Started still on its way.
        if (audible) assertTrue(original.beginPlayback())
        val from = ++now
        step(CallEvent.SpeechStarted(from))
        assertEquals(audible, CallAction.DuckPlayback in actions)
        if (audible) {
            assertFalse(CallAction.StopPlayback() in actions)
            return
        }
        assertTrue(CallAction.StopPlayback() in actions)
        assertFalse(original.beginPlayback())
        step(CallEvent.Playback(++now, original.utteranceId, PlaybackState.Stopped))
        if (withdraw) delete()
        step(CallEvent.Tick(++now))
        assertEquals(1, reports().size)
        step(CallEvent.SpeechSegment(++now, from, now, ""))
        if (withdraw) {
            assertEquals(1, reports().size)
        } else {
            val resumed = reports().single { it.utteranceId != original.utteranceId }
            assertEquals(original.text, resumed.text)
            assertTrue(resumed.beginPlayback())
            step(CallEvent.Playback(++now, resumed.utteranceId, PlaybackState.Started))
            step(CallEvent.Playback(++now, resumed.utteranceId, PlaybackState.Finished))
        }
        step(CallEvent.SettingsChanged(++now, CallSettings()))
        ask("milk")
        assertEquals(if (withdraw) 0 else 1, actions.count { it is CallAction.SendVoiceTurn })
    }

    @Test fun twoRecoveredReadingsKeepTheirOrderThroughPostponementAndLateStop() = recoveredReadings(true)
    @Test fun stoppingTheSecondReadingReleasesOnlyTheFirstJob() = recoveredReadings(false)

    private fun recoveredReadings(finishSecond: Boolean) {
        start()
        ask("eggs")
        message("Added milk.")
        finish()
        stream(ConversationEvent.TurnStarted(4, "otto", "b", sends.last().clientTurnId))
        stream(ConversationEvent.BotText(5, "otto", "eggs", "b", "Added eggs.", complete = true))
        stream(ConversationEvent.TurnCompleted(6, "otto", "b", "success", verifiedResultSeq = 5))
        step(CallEvent.SettingsChanged(++now, CallSettings(handsFree = true)))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        fun reports() = actions.filterIsInstance<CallAction.Speak>().filter { it.verifiedResult }
        step(CallEvent.Tick(++now))
        val postponed = reports().single()
        val from = ++now
        step(CallEvent.SpeechStarted(from))
        assertFalse(postponed.beginPlayback())
        step(CallEvent.SpeechSegment(++now, from, now, ""))
        step(CallEvent.Playback(++now, postponed.utteranceId, PlaybackState.Stopped))
        for ((i, text) in listOf("Added milk.", "Added eggs.").withIndex()) {
            step(CallEvent.Tick(++now))
            assertEquals(i + 2, reports().size)
            val reading = reports().last()
            assertEquals(text, reading.text)
            assertTrue(reading.beginPlayback())
            step(CallEvent.Playback(++now, reading.utteranceId, PlaybackState.Started))
            step(CallEvent.Tick(++now))
            assertEquals(i + 2, reports().size)
            val end = if (i == 0 || finishSecond) PlaybackState.Finished else PlaybackState.Stopped
            step(CallEvent.Playback(++now, reading.utteranceId, end))
        }
        step(CallEvent.SettingsChanged(++now, CallSettings()))
        ask("milk")
        ask("eggs")
        val expected = if (finishSecond) listOf("milk", "eggs") else listOf("milk")
        assertEquals(expected.map { "Otto, add $it to the list" }, actions.filterIsInstance<CallAction.SendVoiceTurn>().map { it.text })
    }

    @Test fun aGapRevokesAnUnclaimedReport() = revokeQueuedReport { report(RunEvent.ReplayGap("otto")) }
    @Test fun aGapAfterRestartRevokesAClaimedReport() =
        revokeQueuedReport(claimed = true) { report(RunEvent.BackendRestarted("otto", replayGap = true)) }
    @Test fun anEditOfTheSameMessageRevokesAClaimedReport() = revokeQueuedReport(claimed = true) { correction() }

    private fun correction() =
        stream(ConversationEvent.BotText(4, "otto", "message", "a", "Milk was not added.", complete = true))

    @Test fun aGapWhileTalkIsHeldInvalidatesTheParkedReport() = parkedReport { report(RunEvent.ReplayGap("otto")) }
    @Test fun restartWhileTalkIsHeldRetiresTheParkedReport() = parkedReport { report(RunEvent.BackendRestarted("otto")) }
    @Test fun anEditWhileTalkIsHeldInvalidatesTheParkedReport() = parkedReport { correction() }

    private fun parkedReport(invalidate: () -> Unit) {
        start()
        step(CallEvent.TalkPressed(++now))
        message("Added milk.")
        finish()
        invalidate()
        step(CallEvent.TalkReleased(++now))
        step(CallEvent.EndOfTurn(++now))
        assertTrue(marked.isEmpty())
        assertTrue("check before repeating" in spoken.single())
    }

    @Test fun aGapCanWithdrawAReportWaitingInDirect() = waitingInDirect { report(RunEvent.ReplayGap("otto")) }
    @Test fun anEditCanWithdrawAReportWaitingInDirect() = waitingInDirect { correction() }
    @Test fun anotherBotsGapLeavesTheReportAlone() = waitingInDirect(intact = true) { report(RunEvent.ReplayGap("rose")) }

    private fun waitingInDirect(intact: Boolean = false, change: () -> Unit) {
        start()
        message("Added milk.")
        finish()
        step(CallEvent.PhoneHold(++now, held = true))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        change()
        step(CallEvent.PhoneHold(++now, held = false))
        step(CallEvent.Tick(++now))
        assertEquals(if (intact) 1 else 0, actions.count { it is CallAction.Speak && it.verifiedResult })
        ask("milk")
        assertTrue(actions.none { it is CallAction.SendVoiceTurn })
        assertEquals(1, sends.size)
    }

    private fun revokeQueuedReport(claimed: Boolean = false, revoke: () -> Unit) {
        start()
        message("Added milk.")
        finish()
        val queued = (marked.single() as CallAction.PassContextToLiveVoice).pendingResult!!
        if (claimed) assertTrue(queued.beginReading()) // Rendering, no audio yet.
        revoke()
        assertFalse(queued.beginReading())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        assertTrue(actions.none { it is CallAction.Speak && it.verifiedResult })
    }

    @Test fun anEmptyRevisionCannotBeFilledInByReplay() {
        start()
        message("")
        message("Added milk.")
        finish()
        assertTrue(marked.isEmpty())
        assertTrue("check before repeating" in spoken.single())
    }

    @Test fun aReplayCannotRollBackTheCorrectionBeforeCompletion() {
        start()
        message("Added milk.")
        correction()
        message("Added milk.")
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":2""")
        assertTrue(marked.isEmpty())
        assertTrue("check before repeating" in spoken.single())
    }

    @Test fun conflictingCopiesCannotEarnAReading() = copiedPosition(direct = false)
    @Test fun conflictingEarlyCopiesCannotEarnAReadingInDirect() = copiedPosition(direct = true)
    @Test fun identicalCopiesBeforeAndAfterCompletionKeepOneReport() =
        copiedPosition(direct = false, identical = true)

    private fun copiedPosition(direct: Boolean, identical: Boolean = false) {
        if (!direct) start()
        message("Added milk.")
        message(if (identical) "Added milk." else "Rejected.")
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        finish(client = first)
        message("Added milk.")
        val line = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        if (identical) {
            assertEquals("Otto says: Added milk.", line)
            assertTrue((marked.single() as CallAction.PassContextToLiveVoice).pendingResult!!.beginReading())
        } else {
            assertTrue(marked.isEmpty())
            assertTrue(line, "check before repeating" in line)
        }
    }

    @Test fun aDisputedCopyWhileTalkIsHeldRevokesTheReport() = parkedReport { message("Too late.") }
    @Test fun aDisputedCopyRevokesTheQueuedLiveReading() = revokeQueuedReport { message("Rejected.") }
    @Test fun aDisputedCopyRevokesTheTransferredReading() = waitingInDirect { message("Rejected.") }

    @Test fun aCorrectedBotReportMaySayTheActionFailed() {
        report(send())
        message("Added milk.")
        stream(ConversationEvent.BotText(3, "otto", "message", "a", "I couldn't add milk.", complete = true))
        report(ConversationEvent.BotText(4, "otto", "notice", null, "News", true).toRunEvent())
        start()
        wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":3""")
        assertEquals(listOf("Otto says: I couldn't add milk."), spoken)
        assertEquals(1, marked.size)
    }

    @Test fun deliveryAndACompletedRunCannotVerifyAClaim() = unwitnessed("", false)
    @Test fun anEarlierDraftCannotVerifyAReplacementInDirect() = unwitnessed(""","verified_result_seq":2""", true)
    @Test fun quotedEvidenceCannotVerifyAClaim() = unwitnessed(",\"verified_result_seq\":\"2\"", false)

    private fun unwitnessed(extra: String, direct: Boolean) {
        report(send())
        start()
        message("Added milk.")
        if (direct) {
            stream(ConversationEvent.BotText(3, "otto", "message", "a", "Added eggs.", true))
            step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        }
        wireCompletion(""""outcome":"success","outcome_confirmed":true$extra""")
        assertTrue(marked.isEmpty())
        val result = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(result, "check before repeating" in result)
        assertTrue("Added milk." !in result && "Added eggs." !in result)
    }

    @Test fun confirmedOutcomeReportsTheRealResultOnce() {
        report(send())
        start()
        message("Added milk.")
        assertTrue(marked.isEmpty())
        repeat(2) { wireCompletion(""""outcome":"success","outcome_confirmed":true,"verified_result_seq":2""") }
        assertEquals(1, marked.size)
        assertEquals(listOf("Otto says: Added milk."), spoken)
    }

    @Test fun provisionalOutcomeAfterFallbackStillBelongsToTheHandOff() {
        report(send())
        start()
        message("Adding milk")
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        wireCompletion(""""outcome":"success","outcome_confirmed":false""")
        assertTrue(actions.filterIsInstance<CallAction.Speak>().single().text.contains("check before repeating", true))
        ask("milk")
        assertTrue(actions.none { it is CallAction.SendVoiceTurn })
        assertEquals(1, sends.size)
    }

    @Test fun legacyOutcomeStillLetsAnOrdinaryDirectReplyPlay() {
        report(send())
        start()
        message("Added milk.")
        finish()
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Added milk.")))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        // The provider's words did not consume the marked report. Hear it
        // in Direct, then start a distinct run on the same bot's stream.
        val reading = actions.filterIsInstance<CallAction.Speak>().single()
        assertTrue(reading.verifiedResult)
        assertEquals("Added milk.", reading.text)
        step(CallEvent.Playback(++now, reading.utteranceId, PlaybackState.Started))
        step(CallEvent.Playback(++now, reading.utteranceId, PlaybackState.Finished))
        ask("eggs")
        val client = actions.filterIsInstance<CallAction.SendVoiceTurn>().single().clientTurnId
        stream(ConversationEvent.TurnStarted(4, "otto", "b", client))
        stream(ConversationEvent.BotText(5, "otto", "eggs", "b", "How many eggs?", complete = true))
        wireCompletion(""""outcome":"success"""", client, "b")
        val answer = actions.filterIsInstance<CallAction.Speak>().single { !it.verifiedResult }
        assertEquals("How many eggs?", answer.text)
    }

    private fun checkUnknownEffect(outcome: String) = checkUnknownEffect { finish(outcome) }

    private fun checkUnknownEffect(complete: () -> Unit) {
        report(send())
        start()
        message("Added milk.")
        complete()
        assertTrue(marked.isEmpty())
        assertTrue(spoken.single().contains("check before repeating"))
        assertTrue(spoken.none { "Added milk" in it || "didn't accept" in it })
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Check first.")))
        ask("milk")
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        ask("milk")
        ask("milk", text = "Add milk to the list.")
        step(CallEvent.EndRequested(++now))
        assertEquals(1, sends.size)
        assertTrue(actions.none { it is CallAction.SendVoiceTurn })
        assertEquals(listOf(first), backend.delivered.map { it.clientMessageId })
    }

    @Test fun wrongBotOrRunCannotSupplyTheResultOrReleaseTheQueue() = competingFinish("unrelated")
    @Test fun aCompetingClientCannotReleaseTheQueueOrCertifyTheReply() = competingFinish("a")

    private fun competingFinish(run: String) {
        report(loseResponse())
        ask("eggs")
        start("wrong", bot = "rose")
        finish("failure", bot = "rose", id = "wrong")
        start()
        start("other")
        finish("failure", id = "other", seq = 3)
        finish("failure", id = run, client = "foreign", seq = 4)
        finish("failure", bot = "rose", seq = 4)
        assertTrue(spoken.isEmpty())
        message("Added milk.")
        message("Wrong bot.", bot = "rose")
        finish(seq = 5)
        if (run == "a") {
            assertTrue(marked.isEmpty())
            assertTrue("check before repeating" in spoken.single())
            assertEquals(1, sends.size)
        } else {
            assertEquals(listOf("Otto says: Added milk."), spoken)
            assertEquals(2, sends.size)
        }
    }

    private fun failedFinish() = stream(ConversationEvent.TurnCompleted(3, "otto", "a", "failure", clientMessageId = first))

    @Test fun aFailedReplayRevokesTheReportBehindTalk() = parkedReport { failedFinish() }
    @Test fun aFailedReplayRevokesTheQueuedLiveReading() = revokeQueuedReport { failedFinish() }
    @Test fun aFailedReplayRevokesTheTransferredReading() = waitingInDirect { failedFinish() }
    @Test fun aDisputedFinishCannotReassignEvidence() = revokeQueuedReport(claimed = true) {
        stream(ConversationEvent.TurnCompleted(3, "otto", "a", "success", clientMessageId = first, verifiedResultSeq = 1))
    }
    @Test fun aDisputedFinishCannotChangeTheClient() = waitingInDirect { finish(client = "other") }
    @Test fun anotherBotsFailureLeavesTheTransferredReadingAlone() = waitingInDirect(intact = true) {
        finish("failure", bot = "rose")
    }

    @Test fun duplicateEvidenceCannotRewriteAResultHeldDuringTalk() {
        val lost = loseResponse()
        report(lost)
        start()
        start()
        step(CallEvent.TalkPressed(++now))
        message("Added milk.")
        finish()
        report(lost)
        message("Added milk.") // A genuine duplicate retains both the position and the words.
        finish()
        assertTrue(spoken.isEmpty())
        step(CallEvent.TalkReleased(++now))
        step(CallEvent.EndOfTurn(++now))
        finish()
        assertEquals(listOf("Otto says: Added milk."), spoken)
    }

    @Test fun slowSendStaysTrackedPastTheStartTimeoutWithoutInvitingARetry() {
        val lost = loseResponse()
        ask("eggs")
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        report(lost)
        step(CallEvent.Tick(++now))
        assertEquals(1, sends.size)
        assertEquals(listOf("I can't confirm whether Otto finished that job. Please check before repeating it."), spoken)
        start()
        message("Added milk.")
        finish()
        assertEquals("Otto says: Added milk.", spoken.last())
        assertEquals(2, sends.size)
    }

    @Test fun hangUpDoesNotSendQueuedJobsOrReactToLateEvidence() {
        report(loseResponse())
        ask("eggs")
        assertEquals(1, sends.size)
        ask("bread")
        step(CallEvent.EndRequested(++now))
        assertEquals(listOf("Otto, add milk to the list"), sends.map { it.text })
        assertEquals(2, actions.filterIsInstance<CallAction.EndCall>().single().unsentHandOffs)
        val count = actions.size
        start()
        message("Added milk.")
        finish()
        assertEquals(count, actions.size)
    }

    @Test fun changingPunctuationOnFallbackCannotRepeatPossiblyDeliveredWork() {
        report(loseResponse())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        step(CallEvent.TalkPressed(++now))
        val from = now
        now += 1_000
        step(CallEvent.TalkReleased(now))
        val to = now
        step(CallEvent.SpeechSegment(++now, from, to, "Otto add MILK to the list."))
        step(CallEvent.EndOfTurn(++now))

        assertEquals(1, sends.size)
        assertTrue(actions.none { it is CallAction.SendVoiceTurn })
        assertTrue(actions.filterIsInstance<CallAction.Speak>().single().text.contains("check before repeating"))
    }

    @Test fun fallbackNeverResendsAndTheBotCanStillAnswer() {
        report(loseResponse())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        start()
        message("Added milk.")
        finish()
        assertTrue(actions.none { it is CallAction.SendVoiceTurn || it is CallAction.NoAnswer })
        assertEquals(listOf("Added milk."), actions.filterIsInstance<CallAction.Speak>().map { it.text })
    }

    @Test fun anUnreadableReceiptOrProxyErrorIsNotARefusal() {
        for (failure in listOf(BackendException.BadAnswer(Exception()), BackendException.Http(502, "bad gateway"))) {
            backend.failNextSend = failure
            report(send())
            assertEquals(emptyList<String>(), spoken)
        }
    }

    @Test fun drainAfterRedirectCanReturn503EvenWhenTheJobWasDelivered() {
        MockWebServer().use { server ->
            server.start()
            val client = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" })
            server.enqueue(MockResponse.Builder().code(503).body("""{"error":{"code":"not_accepted"}}""").build())
            report(runBlocking { CallRuntime.sendHandOff(client, sends.single()) {} })
            assertEquals(1, server.requestCount)
            assertTrue("a drain response cannot disprove delivery", spoken.isEmpty())
            start()
            message("Added milk.")
            finish()
            assertEquals(listOf("Otto says: Added milk."), spoken)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun evenAnImmediateRetryHeaderCannotReplayAHandOff() {
        MockWebServer().use { server ->
            server.start()
            val client = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "fixture" })
            server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
            server.enqueue(MockResponse.Builder().code(503).build())
            report(runBlocking { CallRuntime.sendHandOff(client, sends.single()) {} })
            assertEquals("the HTTP stack must not replay a possible effect", 1, server.requestCount)
            assertTrue(spoken.isEmpty())
            start()
            message("Added milk.")
            finish()
            assertEquals(listOf("Otto says: Added milk."), spoken)
        }
    }

    @Test fun anEarlierForeignFinishCannotCertifyOurJob() = foreignFinish(direct = false)
    @Test fun anEarlierForeignFinishCannotCertifyOurJobInDirect() = foreignFinish(direct = true)
    @Test fun anotherRunCannotLendItsFinishPosition() = foreignFinish(direct = false, otherRun = true)

    private fun foreignFinish(direct: Boolean, otherRun: Boolean = false) {
        report(loseResponse())
        ask("eggs")
        message("Added milk.")
        finish(client = "other", id = if (otherRun) "b" else "a")
        assertTrue(spoken.isEmpty())
        assertEquals(1, sends.size)
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        finish(client = first)
        start()
        finish(client = first)
        assertTrue(marked.isEmpty())
        val warning = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(warning, "check before repeating" in warning)
        assertEquals(listOf(first), backend.delivered.map { it.clientMessageId })
        assertEquals(1, sends.size)
    }

    @Test fun aReassignedFinishRevokesTheReportBehindTalk() = parkedReport { finish("failure", id = "b") }
    @Test fun aReassignedFinishRevokesTheQueuedReport() = revokeQueuedReport { finish(id = "b") }
    @Test fun aReassignedFinishRevokesTheTransferredReport() = waitingInDirect { finish("failure", id = "b") }
    @Test fun aDifferentFinishAtANewPositionIsIndependent() = waitingInDirect(intact = true) {
        finish("failure", id = "b", seq = 4)
    }
    @Test fun aCompleteNewEpochRetiresTheOldDirectReport() = waitingInDirect {
        report(RunEvent.BackendRestarted("otto"))
    }

    @Test fun anotherBotsRestartLeavesTheDirectReportAlone() = waitingInDirect(intact = true) {
        report(RunEvent.BackendRestarted("rose"))
    }

    @Test fun aCompleteNewEpochRetiresAClaimedLiveReport() = revokeQueuedReport(claimed = true) {
        report(RunEvent.BackendRestarted("otto"))
    }

    @Test fun aNewEpochCanReuseAFinishPosition() {
        finish("failure", id = "b")
        report(RunEvent.BackendRestarted("otto"))
        start()
        message("Added milk.")
        finish()
        assertEquals(1, marked.size)
        assertEquals("Otto says: Added milk.", spoken.last())
    }

    private fun botWords(raw: String, type: String = "message.completed") = ContractCodec.decodeEvent(
        """{"type":"$type","bot":"otto","seq":2,"data":{"turn_id":"a","message_id":"message","text":$raw}}""",
    )

    @Test fun aBooleanReplacementLeavesTheOutcomeUnconfirmed() {
        report(loseResponse())
        start()
        message("Added milk.")
        report(botWords("false").toRunEvent())
        finish()
        assertTrue(marked.isEmpty())
        assertTrue(spoken.single().contains("check before repeating"))
        assertEquals(1, sends.size)
    }

    @Test fun lateStringsCannotRepairAnUnreadableAnswer() {
        report(loseResponse())
        start()
        report(botWords("42").toRunEvent())
        finish()
        assertTrue(spoken.single().contains("can't confirm"))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check first.")))
        report(botWords("false").toRunEvent())
        assertEquals(1, spoken.size)
        report(botWords(""""42"""").toRunEvent())
        assertTrue(marked.isEmpty())
        assertEquals(1, spoken.size)
        assertEquals(1, sends.size)
    }

    @Test fun aMalformedMessageDoesNotEditTheConversationEither() {
        for (type in listOf("message.delta", "message.completed")) {
            for (raw in listOf("null", "false", "42", "[]", "{}")) {
                assertTrue("$type / $raw", botWords(raw, type) is ConversationEvent.Unknown)
            }
        }
    }

    @Test fun booleanRunIsNotAStringIdentity() = malformedRun("false")
    @Test fun numericRunIsNotAStringIdentity() = malformedRun("17")

    private fun malformedRun(raw: String) {
        report(loseResponse())
        fun event(type: String, id: String, extra: String) = report(ContractCodec.decodeEvent(
            """{"type":"$type","bot":"otto","seq":1,"data":{"turn_id":$id,$extra}}""",
        ).toRunEvent())
        val success = """"client_message_id":"$first","outcome":"success","outcome_confirmed":true"""
        event("message.completed", raw, """"message_id":"other","text":"Other answer"""")
        event("turn.completed", raw, success)
        assertEquals("malformed identity $raw", emptyList<String>(), spoken)
        assertTrue(actions.filterIsInstance<CallAction.AppendTranscript>().none { it.line.text == "Other answer" })
        // The damaged message leaves this job unconfirmed, even if later frames are intact.
        event("turn.started", "true", """"client_message_id":"$first"""")
        val valid = "\"$raw\""
        event("message.completed", valid, """"message_id":"milk","text":"Added milk."""")
        event("turn.completed", valid, success)
        assertTrue(marked.isEmpty())
        assertTrue(spoken.single().contains("check before repeating"))
        assertEquals(1, sends.size)
    }

    @Test fun aDamagedStartIsNotAMissedStart() = damagedBoundary("turn.started", false)
    @Test fun aDamagedStartIsNotAMissedStartInDirect() = damagedBoundary("turn.started", true)
    @Test fun aDamagedFinishCannotBeIgnored() = damagedBoundary("turn.completed", false)
    @Test fun aDamagedFinishCannotBeIgnoredInDirect() = damagedBoundary("turn.completed", true)

    private fun damagedBoundary(type: String, direct: Boolean) {
        report(loseResponse())
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        for (id in listOf("true", "17", "\"  \"", "null", null)) {
            val field = id?.let { """"turn_id":$it,""" }.orEmpty()
            val boundary = ContractCodec.decodeEvent(
                """{"type":"$type","bot":"otto","seq":1,"data":{${field}"client_message_id":"other"}}""",
            )
            assertEquals("$type / $id", RunEvent.ReplayGap("otto"), boundary.toRunEvent())
            stream(boundary)
        }
        message("Added milk.", id = "17")
        finish(id = "17", client = first)
        assertTrue(marked.isEmpty())
        val line = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(line, "check before repeating" in line)
        assertEquals(1, sends.size)
    }

    @Test fun aStringThatLooksLikeANumberIsStillAnOpaqueId() {
        report(loseResponse())
        report(ContractCodec.decodeEvent(
            """{"seq":1,"type":"turn.started","bot":"otto","data":{"turn_id":"17","client_message_id":"$first"}}""",
        ).toRunEvent())
        report(ContractCodec.decodeEvent(
            """{"seq":2,"type":"message.completed","bot":"otto","data":{"turn_id":"17","message_id":"m","text":"42"}}""",
        ).toRunEvent())
        finish(id = "17", client = first)
        assertEquals("Otto says: 42", spoken.single())
        assertEquals(1, marked.size)
    }

    @Test fun blankRunCannotJoinAnUnrelatedMessageAfterAMissedStart() = blankRun("", started = false)
    @Test fun blankRunCannotBindAtStartOrRecoverLateWords() = blankRun("  ", started = true)

    private fun blankRun(id: String, started: Boolean) {
        report(loseResponse())
        if (started) report(RunEvent.TurnStarted("otto", id, first))
        val words = RunEvent.BotMessage("otto", id, "other", "Other answer", complete = true)
        if (!started) report(words)
        report(RunEvent.TurnCompleted("otto", id, first, "success"))
        if (started) report(words)
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        assertTrue(spoken.toString(), "check before repeating" in spoken.single())
        assertTrue(actions.filterIsInstance<CallAction.AppendTranscript>().none { it.line.text == words.text })
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check first.")))
        message("Added milk.")
        finish(client = first)
        assertEquals("Otto says: Added milk.", spoken.last())
        assertEquals(2, spoken.size)
        assertEquals(1, sends.size)
    }

    @Test fun aMalformedClientCannotInheritTheRunOwner() = malformedClient(false)
    @Test fun aMalformedClientCannotInheritTheRunOwnerInDirect() = malformedClient(true)

    private fun malformedClient(direct: Boolean) {
        report(send())
        ask("eggs")
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        start()
        message("Added milk.")
        for (raw in listOf("false", "17", "\"  \"", "null", "[]", "{}")) {
            val finish = ContractCodec.decodeEvent(
                """{"bot":"otto","type":"turn.completed","seq":3,"data":{"turn_id":"a","client_message_id":$raw,
                    "outcome":"success","outcome_confirmed":true,"verified_result_seq":2}}""",
            )
            assertEquals(raw, RunEvent.ReplayGap("otto"), finish.toRunEvent())
            stream(finish)
            assertEquals(raw, 1, sends.size)
            assertTrue(raw, marked.isEmpty())
        }
    }

    @Test fun aForeignStartCannotBeTreatedAsAMissedStart() = foreignStart(false)
    @Test fun aForeignStartStillOwnsTheRunInDirect() = foreignStart(true)

    private fun foreignStart(direct: Boolean) {
        report(loseResponse())
        ask("eggs")
        if (direct) step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        start(client = "other")
        message("Added milk.")
        finish(client = first)
        start() // A repeated start with our ID cannot rewrite the owner either.
        finish(client = first)
        assertTrue(marked.isEmpty())
        assertEquals(1, sends.size)
        val line = if (direct) actions.filterIsInstance<CallAction.Speak>().single().text else spoken.single()
        assertTrue(line, "check before repeating" in line)
    }

    @Test fun aConflictingStartInvalidatesAReportWaitingBehindTalk() {
        report(send())
        start()
        step(CallEvent.TalkPressed(++now))
        message("Added milk.")
        finish()
        start(client = "other")
        step(CallEvent.TalkReleased(++now))
        step(CallEvent.EndOfTurn(++now))
        assertTrue(marked.isEmpty())
        assertTrue(spoken.single().contains("check before repeating"))
    }

    @Test fun aVerifiedRefusalAfterFallbackIsNeverPrefacedWithDone() {
        report(send())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        start()
        report(RunEvent.Tool("otto", "a", "list", false))
        message("The list refused the change.")
        finish()
        val cues = actions.filterIsInstance<CallAction.PlayCue>().map { it.cue }
        assertTrue(Cue.Working in cues)
        assertFalse(Cue.Done in cues)
        assertTrue((marked.single() as CallAction.Speak).text.contains("refused"))
    }

    @Test fun aCompletionWithBothIdsCanRecoverAMissedStart() {
        report(loseResponse())
        message("Added milk.")
        finish(client = first)
        assertEquals(listOf("Otto says: Added milk."), spoken)
    }

    @Test fun aJobWaitingBehindAnUnconfirmedSendIsNeverPromisedAsRunning() {
        report(loseResponse())
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check first.")))
        ask("eggs")
        val note = actions.filterIsInstance<CallAction.SendToLiveVoice>().last().note.orEmpty()
        assertTrue(note, note.contains("still waiting") && !note.contains("is working on it"))
        assertTrue(note, "has not sent it" in note && "ending the call" in note && "has passed" !in note)
        assertEquals(1, sends.size)
    }

    @Test fun forgottenTalkEndsWithAcceptedButSilentHandOff() = forgottenTalk(started = false)
    @Test fun forgottenTalkEndsWhenAStartedHandOffGoesSilent() = forgottenTalk(started = true)

    private fun forgottenTalk(started: Boolean) {
        report(send())
        if (started) start()
        step(CallEvent.TalkPressed(++now))
        val ceiling = now + CallEngine.TALK_ON_CEILING_MS
        step(CallEvent.Tick(now + if (started) CallEngine.TURN_QUIET_TIMEOUT_MS else CallEngine.TURN_START_TIMEOUT_MS))
        step(CallEvent.Tick(ceiling - 1))
        assertTrue(engine.micOpen)
        assertTrue(actions.none { it is CallAction.EndCall })
        val before = actions.size
        step(CallEvent.Tick(ceiling))
        assertEquals(listOf(CallAction.CloseGate, CallAction.EndCall(EndReason.Idle)), actions.drop(before))
        step(CallEvent.Tick(ceiling + 1))
        assertTrue(!engine.micOpen && spoken.isEmpty())
        assertEquals(1, actions.count { it is CallAction.EndCall })
    }

    @Test fun aStartedRunOutlivesTheTalkCeilingEvenWhenItsReceiptWasLost() {
        report(loseResponse())
        start()
        step(CallEvent.TalkPressed(++now))
        repeat(30) { index ->
            now += 60_000
            stream(ConversationEvent.ToolStarted(2L + index, "otto", "tool-$index", "a", "private-fixture"))
            step(CallEvent.Tick(now))
        }
        assertTrue(actions.none { it is CallAction.EndCall })
        step(CallEvent.TalkReleased(++now))
        step(CallEvent.EndOfTurn(++now))
        message("Added milk.")
        finish()
        assertEquals(listOf("Otto says: Added milk."), spoken)
    }

    @Test fun resumedWorkKeepsTheNextJobQueuedUntilTheRealCompletion() = resumedWork(completes = true)
    @Test fun resumedWorkCanGoIdleAgainWithoutAnotherWarning() = resumedWork(completes = false)

    private fun resumedWork(completes: Boolean) {
        report(send())
        ask("eggs")
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        assertTrue(spoken.single().contains("check before repeating"))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check.")))
        now += CallEngine.IDLE_END_MS - 10
        start()
        message("Added milk.")
        now += 20
        step(CallEvent.Tick(now))
        assertTrue("matching progress must prevent automatic hang-up", actions.none { it is CallAction.EndCall })
        assertEquals("eggs still queued", 1, sends.size)
        if (completes) {
            finish()
            assertEquals("Otto says: Added milk.", spoken.last())
            assertEquals(2, spoken.size)
        } else {
            now += CallEngine.TURN_QUIET_TIMEOUT_MS
            step(CallEvent.Tick(now))
            assertTrue(actions.none { it is CallAction.EndCall })
            now += CallEngine.IDLE_END_MS
            step(CallEvent.Tick(now))
            assertEquals(listOf(CallAction.EndCall(EndReason.Idle, unsentHandOffs = 1)), actions.filterIsInstance<CallAction.EndCall>())
            assertEquals("no second warning", 1, spoken.size)
        }
        val expected = if (completes) listOf("milk", "eggs") else listOf("milk")
        assertEquals(expected.map { "Otto, add $it to the list" }, sends.map { it.text })
    }

    @Test fun noEvidenceDoesNotHoldTheCallOpenForever() {
        report(loseResponse())
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        assertTrue(spoken.single().contains("can't confirm"))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check first.")))
        now += CallEngine.IDLE_END_MS
        step(CallEvent.Tick(now))
        assertEquals(1, actions.filterIsInstance<CallAction.EndCall>().size)
    }

    @Test fun aSuccessWithoutTheResultIsNotProofOfFailure() {
        report(loseResponse())
        start()
        ask("eggs")
        finish()
        assertTrue(spoken.single().contains("can't confirm"))
        assertEquals(2, sends.size)
    }

    @Test fun delayedStreamAfterReceiptCannotTurnAnAcceptedJobIntoFailure() {
        report(send())
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        assertTrue(spoken.single().contains("can't confirm"))
        start()
        message("Added milk.")
        finish()
        finish()
        assertEquals("Otto says: Added milk.", spoken.last())
        assertEquals(2, spoken.size)
    }

    @Test fun aReceiptAndSuccessfulCompletionWithoutWordsCannotMeanFailure() {
        report(send())
        start()
        finish()
        assertTrue(spoken.single().contains("can't confirm"))
    }

    @Test fun aReplyAfterTheFinalBoundaryCannotCertifyMissingWords() {
        report(send())
        start()
        finish()
        assertTrue(spoken.single().contains("can't confirm"))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Please check first.")))
        // v0 closes the evidence window at completion, even on a complete replay.
        assertNull(ConversationEvent.StreamOpened(3, "otto", "epoch", restarted = false).toRunEvent())
        message("Wrong bot.", bot = "rose")
        message("Recovered.")
        message("Replayed.")
        finish()
        assertTrue(marked.isEmpty())
        assertEquals(1, spoken.size)
        assertTrue(spoken.single().contains("check before repeating"))
        assertEquals(1, sends.size)
    }

    @Test fun aReplayGapCannotRestoreMissingWordsFromAnUncertainRun() {
        report(send())
        start()
        finish()
        stream(ConversationEvent.StreamOpened(3, "otto", "epoch", restarted = false, replayGap = true))
        message("Stale.")
        assertTrue(marked.isEmpty())
        assertTrue(spoken.single().contains("can't confirm"))
    }

    @Test fun onlyTheInFlightJobIsAffectedByAReplayGap() {
        report(loseResponse())
        start()
        ask("eggs")
        stream(ConversationEvent.StreamOpened(1, "otto", "epoch", restarted = false, replayGap = true))
        assertEquals(1, sends.size)
        message("Added milk.")
        finish()
        assertTrue(marked.isEmpty())
        assertEquals(2, sends.size)
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Said("Check first.")))
        start("b", client = sends.last().clientTurnId)
        stream(ConversationEvent.BotText(5, "otto", "eggs", "b", "Added eggs.", complete = true))
        stream(ConversationEvent.TurnCompleted(6, "otto", "b", "success", verifiedResultSeq = 5))
        assertEquals(1, marked.size)
        assertEquals("Otto says: Added eggs.", spoken.last())
    }

    @Test fun missingWordsCannotBeSuppliedByAnotherEpoch() {
        report(send())
        start()
        finish()
        report(RunEvent.BackendRestarted("otto"))
        message("Stale.")
        assertTrue(spoken.single().contains("can't confirm"))
    }

    @Test fun aRestartAfterStartFreesOttoForDifferentWorkWithoutRepeatingTheFirstAsk() {
        report(loseResponse())
        start()
        ask("milk")
        ask("eggs")
        report(RunEvent.BackendRestarted("otto"))
        assertTrue(spoken.single().contains("can't confirm"))
        assertEquals(listOf("Otto, add milk to the list", "Otto, add eggs to the list"), sends.map { it.text })
        message("Old answer")
        finish()
        assertEquals(1, spoken.size)
        assertEquals(2, sends.size)
    }

    @Test fun aRepeatWhileUnconfirmedDoesNotExecuteAgainOnCompletionOrHangUp() {
        report(loseResponse())
        ask("milk")
        start()
        message("Added milk.")
        finish()
        step(CallEvent.EndRequested(++now))
        assertEquals(1, sends.size)
    }

    @Test fun liveSpeechHoldsTheWarningUntilMatchingEvidenceCanSupersedeIt() {
        report(loseResponse())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Speaking(true)))
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        assertTrue(spoken.isEmpty())
        start()
        message("Added milk.")
        finish()
        assertTrue(spoken.isEmpty())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Speaking(false)))
        step(CallEvent.Tick(++now))
        assertEquals(listOf("Otto says: Added milk."), spoken)
    }

    @Test fun losingLiveDuringRecognitionStillTracksTheJobThroughALostReceipt() {
        val call = CallEngine("recognition")
        val trace = mutableListOf<CallAction>()
        fun act(event: CallEvent) { trace += call.handle(event) }
        fun say(at: Long, text: String, drop: Boolean) {
            act(CallEvent.TalkPressed(at))
            act(CallEvent.TalkReleased(at + 1_000))
            if (drop) act(CallEvent.LiveVoice(at + 1_010, LiveVoiceEvent.Refused(LiveRefusal.Network)))
            act(CallEvent.SpeechSegment(at + 1_020, at, at + 1_000, text))
            act(CallEvent.EndOfTurn(at + 1_030))
        }
        act(CallEvent.CallStarted(0, CallBot("otto", "Otto"), CallMode.Live))
        say(100, "Otto, add milk", drop = true)
        assertTrue("Live ask sent as a retryable Direct turn", trace.none { it is CallAction.SendVoiceTurn })
        val job = trace.filterIsInstance<CallAction.StartHandOff>().single()
        backend.dropNextResponse = true
        val result = runBlocking { CallRuntime.sendHandOff(backend, job) {} }
        result?.let { act(CallEvent.Run(1_200, it)) }
        say(2_000, "Otto, add milk.", drop = false)
        val warning = trace.filterIsInstance<CallAction.Speak>().single()
        assertTrue(warning.text.contains("check before repeating", ignoreCase = true))
        act(CallEvent.Playback(3_100, warning.utteranceId, PlaybackState.Finished))
        fun receive(at: Long, event: ConversationEvent) = act(CallEvent.Run(at, requireNotNull(event.toRunEvent())))
        receive(30_000, ConversationEvent.TurnStarted(1, "otto", "a", job.clientTurnId))
        receive(30_001, ConversationEvent.BotText(2, "otto", "m", "a", "Added milk.", complete = true))
        val done = ConversationEvent.TurnCompleted(3, "otto", "a", "success", clientMessageId = job.clientTurnId, verifiedResultSeq = 2)
        receive(30_002, done)
        receive(30_003, done)
        act(CallEvent.EndRequested(31_000))
        assertEquals(listOf(job.clientTurnId), backend.delivered.map { it.clientMessageId })
        assertEquals(listOf(job), trace.filterIsInstance<CallAction.StartHandOff>())
        assertTrue(trace.none { it is CallAction.SendVoiceTurn || it is CallAction.NoAnswer })
        assertEquals(listOf(warning.text, "Added milk."), trace.filterIsInstance<CallAction.Speak>().map { it.text })
    }

    @Test fun directFallbackReportsUncertaintyOnceWithoutSendingTheJobAgain() {
        report(loseResponse())
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Quota)))
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        step(CallEvent.Tick(++now))
        assertTrue(actions.filterIsInstance<CallAction.Speak>().single().text.contains("check before repeating", true))
        assertEquals(1, sends.size)
        assertTrue(actions.none { it is CallAction.SendVoiceTurn || it is CallAction.NoAnswer })
    }

    @Test fun knownRefusalStillFailsImmediately() {
        backend.failNextSend = BackendException.NotRouted("otto")
        report(send())
        assertEquals(listOf("Otto didn't accept that job. It didn't start."), spoken)
        ask("eggs")
        assertEquals(2, sends.size)
    }

    @Test fun knownRefusalArrivingAfterFallbackWaitsForThePhone() {
        step(CallEvent.PhoneHold(++now, held = true))
        step(CallEvent.LiveVoice(++now, LiveVoiceEvent.Refused(LiveRefusal.Network)))
        backend.failNextSend = BackendException.NotRouted("otto")
        report(send())
        assertTrue(actions.none { it is CallAction.Speak || it is CallAction.NoAnswer })
        step(CallEvent.PhoneHold(++now, held = false))
        step(CallEvent.Tick(++now))
        assertEquals(first, actions.filterIsInstance<CallAction.NoAnswer>().single().clientTurnId)
        assertEquals("Otto didn't accept that job. It didn't start.", actions.filterIsInstance<CallAction.Speak>().single().text)
        assertTrue(backend.delivered.isEmpty() && spoken.isEmpty())
    }

    private fun play(card: RunEvent): String {
        report(card)
        val id = actions.filterIsInstance<CallAction.Speak>().single().utteranceId
        step(CallEvent.Playback(++now, id, PlaybackState.Started))
        return id
    }

    private fun cutWithTalk(id: String) {
        step(CallEvent.TalkPressed(++now))
        step(CallEvent.Playback(++now, id, PlaybackState.Stopped))
        step(CallEvent.TalkReleased(++now))
        step(CallEvent.Tick(++now))
        assertTrue("still recognising the turn", spoken.isEmpty())
        step(CallEvent.EndOfTurn(++now))
    }

    @Test fun phoneHoldDefersTheCardUntilResume() = heldApproval(closed = false)
    @Test fun phoneHoldDropsACardThatClosedBeforeResume() = heldApproval(closed = true)

    private fun heldApproval(closed: Boolean) {
        report(send())
        start()
        step(CallEvent.PhoneHold(++now, held = true))
        report(RunEvent.ApprovalRequested("otto", "a1", "save the list"))
        step(CallEvent.Tick(++now))
        if (closed) report(RunEvent.CardClosed("otto", "a1"))
        assertTrue("card played during hold", actions.none { it is CallAction.Speak || it is CallAction.PlayCue })
        step(CallEvent.PhoneHold(++now, held = false))
        assertEquals(if (closed) 0 else 1, actions.count { it is CallAction.Speak })
        assertTrue(actions.none { it is CallAction.AnswerApproval })
    }

    @Test fun warningWaitsForApprovalAndTalkWithoutReleasingTheJob() {
        report(loseResponse())
        ask("eggs")
        val id = play(RunEvent.ApprovalRequested("otto", "a1", "save the list"))
        report(RunEvent.BackendRestarted("otto"))
        step(CallEvent.Playback(++now, "old", PlaybackState.Finished))
        assertTrue(spoken.isEmpty())
        cutWithTalk(id)
        assertTrue(spoken.single().contains("can't confirm"))
        assertEquals(1, sends.size)
        start()
        message("Added milk.")
        finish()
        assertEquals("Otto says: Added milk.", spoken.last())
        assertEquals(2, sends.size)
    }

    @Test fun matchingStartCancelsAWarningHeldBehindAQuestion() {
        report(loseResponse())
        val id = play(RunEvent.QuestionAsked("otto", "q1", "Which list?"))
        report(RunEvent.BackendRestarted("otto"))
        start()
        step(CallEvent.Playback(++now, id, PlaybackState.Finished))
        assertTrue(spoken.isEmpty())
        finish("failure")
        assertTrue(spoken.single().contains("check before repeating"))
    }

    @Test fun explicitRefusalAndLaterCompletionKeepTheirOrderAcrossQuestionAndTalk() {
        report(loseResponse())
        step(CallEvent.Roster(++now, listOf(CallBot("otto", "Otto"), CallBot("rose", "Rose"))))
        ask("eggs", "Rose")
        val id = play(RunEvent.QuestionAsked("rose", "q1", "Which list?"))
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        backend.failNextSend = BackendException.NotRouted("rose")
        report(runBlocking { CallRuntime.sendHandOff(backend, sends.last()) {} })
        message("Added milk.")
        finish(client = first)
        failedFinish()
        assertTrue(spoken.isEmpty())
        cutWithTalk(id)
        assertEquals(listOf(
            "Rose didn't accept that job. It didn't start.",
            "I can't confirm whether Otto finished that job. Please check before repeating it.",
        ), spoken)
        assertTrue(marked.isEmpty())
    }

    @Test fun timeoutWarningStaysBehindAnEarlierResultUntilApprovalEnds() {
        report(loseResponse())
        step(CallEvent.Roster(++now, listOf(CallBot("otto", "Otto"), CallBot("rose", "Rose"))))
        ask("eggs", "Rose")
        val id = play(RunEvent.ApprovalRequested("rose", "a1", "save the list"))
        start("b", "rose", sends.last().clientTurnId)
        message("Added eggs.", "rose", "b")
        finish(bot = "rose", id = "b")
        now += CallEngine.TURN_START_TIMEOUT_MS
        step(CallEvent.Tick(now))
        step(CallEvent.Tick(++now))
        assertTrue(spoken.isEmpty())
        step(CallEvent.Playback(++now, id, PlaybackState.Finished))
        assertEquals(listOf(
            "Rose says: Added eggs.",
            "I can't confirm whether Otto finished that job. Please check before repeating it.",
        ), spoken)
    }

    @Test fun hangingUpDuringAPendingWarningDoesNotPublishAnUnconfirmedMessage() {
        report(loseResponse())
        start()
        message("Added milk.")
        play(RunEvent.ApprovalRequested("otto", "a1", "save the list"))
        report(RunEvent.BackendRestarted("otto"))
        step(CallEvent.EndRequested(++now))
        assertTrue(spoken.isEmpty())
        assertTrue(actions.filterIsInstance<CallAction.AppendTranscript>().none { it.line.text == "Added milk." })
    }
}
