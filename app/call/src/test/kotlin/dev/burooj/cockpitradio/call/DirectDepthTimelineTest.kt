package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-310, T-311 and T-314. Scripted replies exercise delivery, not the bot's ability to choose a length. */
class DirectDepthTimelineTest {
    @Test fun `one locked call plays the explanation to the end and times the next ordinary answer separately`() {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val settings = CallSettings(handsFree = true, admission = Admission.Isolated,
            withoutJudge = WithoutJudge.NameOnly, cues = true)
        val call = CallTimeline(CallEngine("depth")).apply {
            judge = FallbackJudge(chain = null)
            judgeLatencyMs = 150
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings,
                roster = listOf(otto), ownVoice = true, startedLocked = true) }
            ticks(untilMs = 55_000)
        }
        val first = "Otto, what keeps the fridge cold"
        val lead = "Otto, explain in depth why"
        val rest = "the label says keep it short"
        val last = "Otto, how cold is it now"
        val short = "The cooling cycle."
        val explanation = "The label is about how long you leave the door open. Warm air enters each time. " +
            "The cooling system has to move that extra heat out again. Moisture can also turn to frost. " +
            "Closing the door quickly reduces both problems."
        val ordinary = "Four degrees."
        call.backend.answers("otto", short, afterMs = 1_000)
        call.backend.answers("otto", explanation, afterMs = 6_000)
        call.backend.answers("otto", ordinary, afterMs = 1_000)
        call.burooj.says(first, 1_000, 2_000)
        call.burooj.says("$lead hold on", 7_000, 8_000)
        call.at(7_900) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("$rest send now", 13_000, 14_000, TurnModelSays.Incomplete)
        call.at(13_900) { CallEvent.KeywordHit(it, Keyword.SendNow) }
        call.at(16_000) { CallEvent.Run(it, RunEvent.Tool("otto", "t_2", "lookup", finished = false)) }
        call.burooj.says("Radio, that felt off", 17_500, 18_500)
        call.burooj.says("mm-hm", 24_000, 24_400)
        call.burooj.says(last, 42_000, 43_000)
        call.burooj.says("Otto, goodbye", 48_000, 49_000)

        call.run(untilMs = 12_000)
        assertEquals(listOf(first), call.backend.received.map { it.text })
        call.speaker.stallAfterMs = 1_000
        call.speaker.stallMs = 1_500
        call.run(untilMs = 40_000)
        call.speaker.stallAfterMs = null
        call.run(untilMs = 55_000)

        val sent = call.actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }
        assertEquals(listOf(first, "$lead $rest", last), call.backend.received.map { it.text })
        assertTrue(call.backend.received.all { it.botId == otto.id })
        assertEquals(listOf(short, explanation, ordinary), call.speaker.spoken.map { it.text })
        assertEquals(listOf(short, explanation, ordinary),
            call.transcript.filter { it.speaker == Speaker.Bot(otto.id) }.map { it.text })
        assertEquals(listOf(24_000L to true, 25_100L to false), call.speaker.volume)
        assertTrue(call.speaker.stoppedAt.isEmpty() && call.backend.cardAnswers.isEmpty())
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertEquals(sent[1].clientTurnId, mark.turnId)
        assertEquals(MarkMoment.Waiting, mark.during)
        assertEquals(settings, mark.settings)
        assertEquals(CallMode.Direct, mark.mode)
        val times = call.actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }
        assertEquals(sent.map { it.clientTurnId }, times.map { it.clientTurnId })
        assertEquals(listOf(1_870L, 6_870L, 1_870L), times.map { it.firstAudioMs })
        assertTrue(times.all { it.waitFrom == WaitFrom.SpeechEnd && it.playbackEnd == PlaybackEnd.Finished })
        val depth = times[1]
        assertEquals(14_000L, depth.speechEndedAt)
        assertEquals(14_550L, depth.sentAt)
        assertEquals(14_630L, depth.botStartedAt)
        assertEquals(20_570L, depth.botDoneAt)
        assertEquals(14_590L, depth.cues.single { it.cue == Cue.HeardYou }.soundedAt)
        assertEquals(16_040L, depth.cues.single { it.cue == Cue.Working }.soundedAt)
        assertEquals(20_870L, depth.firstAudioAt)
        assertEquals(20_870L + explanation.length * call.speaker.msPerChar + 1_500, depth.playbackEndedAt)
        assertEquals(Stalls(1, 1_500), depth.stalls)
        assertEquals(Stalls(0, 0), times.last().stalls)
        assertEquals(listOf(EndReason.Bye), call.actions.mapNotNull { (it.value as? CallAction.EndCall)?.reason })
    }

    @Test fun `asking for the short version cuts the explanation and a replay cannot resume it`() {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        val detail = "Otto, walk me through how the fridge stays cold"
        val shorten = "Otto, give me the short version"
        val next = "Otto, how cold is it now"
        val explanation = "The coolant absorbs heat inside the fridge. The compressor raises its pressure. " +
            "The coils outside release the heat. The coolant then flows back inside and the cycle repeats."
        val replies = listOf(explanation, "It moves heat outside.", "Four degrees.")
        val call = CallTimeline(CallEngine("brief")).apply {
            judge = FallbackJudge(chain = null)
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = true, cues = false),
                roster = listOf(otto), ownVoice = true, startedLocked = true, protectDirect = true) }
            replies.forEach { backend.answers(otto.id, it) }
            burooj.says(detail, 1_000, 2_000)
            burooj.says(shorten, 6_000, 7_000)
            burooj.says(next, 16_000, 17_000)
            ticks(untilMs = 25_000)
            run(12_000)
            // Replay the actual first reply after the short answer, before the next question.
            val original = events.filterIsInstance<CallEvent.Run>().map { it.event }
                .filterIsInstance<RunEvent.BotMessage>().single { it.complete && it.text == explanation }
            at(13_000) { CallEvent.Run(it, original) }
            run(25_000)
        }

        assertEquals(listOf(detail, shorten, next), call.backend.received.map { it.text })
        assertTrue(call.backend.received.all { it.botId == otto.id })
        assertEquals(replies, call.transcript.filter { it.speaker == Speaker.Bot(otto.id) }.map { it.text })
        assertEquals(replies, call.speaker.spoken.map { it.text })
        assertEquals(listOf(6_000L to true), call.speaker.volume)
        val times = call.actions.mapNotNull { (it.value as? CallAction.RecordTiming)?.timing }
        assertEquals(listOf(PlaybackEnd.Stopped, PlaybackEnd.Finished, PlaybackEnd.Finished), times.map { it.playbackEnd })
        assertTrue(checkNotNull(times.first().firstAudioAt) < 6_000 && call.speaker.stoppedAt.single() > 6_000)
        assertTrue(checkNotNull(times[1].playbackEndedAt) < 13_000)
    }
}
