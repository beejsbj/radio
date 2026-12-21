package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-343 #5. The spotter reports a keyword and a time. It does not identify the speaker. */
class ReplyTailCommandTest {
    private val first = "Otto, read the sign"
    private val pending = "Otto, check the blue timetable"

    private fun call(
        mode: CallMode, enrolled: Boolean, waiting: String?, opening: String = first,
    ) = CallTimeline(CallEngine("tail")).apply {
        val otto = CallBot("otto", "Otto", voice = "synthetic")
        judge = FallbackJudge(null)
        judgeLatencyMs = 100
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, cues = false, withoutJudge = WithoutJudge.NameOnly)
        at(0) { CallEvent.CallStarted(it, otto, mode, settings, roster = listOf(otto),
            ownVoice = enrolled, startedLocked = true, protectDirect = enrolled) }
        ticks(untilMs = 12_000)
        burooj.says(opening, 1_000, 2_000)
        if (waiting != null) burooj.says(waiting, 3_000, 4_200, TurnModelSays.Incomplete)
    }

    private fun direct(
        reply: String = "Send now.",
        waiting: String? = pending,
        enrolled: Boolean = true,
        unheard: Boolean = false,
        afterReply: CallTimeline.(Long) -> Unit = {},
    ) = call(CallMode.Direct, enrolled, waiting).apply {
        speaker.firstAudioMs = 600
        if (unheard) speaker.fails(ScriptedSpeaker.Failure.FinishedUnheard) { true }
        backend.answers("otto", reply, afterMs = 2_000)
        if (waiting == "$pending hold on") hit(4_100, Keyword.HoldOn)
        run(untilMs = 5_000)
        val asked = actions.single { it.value is CallAction.Speak }.at
        val end = asked + speaker.firstAudioMs + (if (unheard) 0 else reply.length) * speaker.msPerChar
        check(end > 5_000)
        afterReply(end)
        run(untilMs = 11_000)
        val playback = events.filterIsInstance<CallEvent.Playback>()
        assertEquals(!unheard, playback.any { it.state == PlaybackState.Started })
        assertEquals(end, playback.single { it.state == PlaybackState.Finished }.at)
    }

    private fun CallTimeline.hit(atMs: Long, command: Keyword) = at(atMs) { CallEvent.KeywordHit(it, command) }

    private fun CallTimeline.speech(start: Long, words: String, voice: OwnVoice = OwnVoice.Burooj) {
        burooj.stretch(words, start, start + 450, voice = voice).forEach { (atMs, make) -> at(atMs, make) }
    }

    private fun CallTimeline.sent(): List<Long> {
        assertEquals(listOf(first, pending), backend.received.map { it.text })
        return backend.received.map { it.at }
    }

    private fun shortlyAfterReply(command: Keyword, beforeWords: Boolean, suffix: String): CallTimeline =
        direct(reply = "Done.", waiting = null) { end ->
            val start = end + 30
            at(start) { CallEvent.SpeechStarted(it) }
            at(end + 495) { CallEvent.SpeechSegment(it, start, end + 440, "$pending$suffix", OwnVoice.Burooj) }
            hit(end + if (beforeWords) 465 else 540, command)
            if (command == Keyword.HoldOn) at(9_500) { CallEvent.TalkPressed(it) }
        }

    @Test fun aSupportedHoldInTheTailKeepsTheRequestBackInEitherOrder() {
        for (early in listOf(false, true)) {
            val held = shortlyAfterReply(Keyword.HoldOn, early, " hold on")
            assertTrue(held.sent().last() >= 9_500)
        }
    }

    @Test fun aSupportedSendInTheTailActsOnTheWholeRequestInEitherOrder() {
        for (early in listOf(false, true)) {
            val sent = shortlyAfterReply(Keyword.SendNow, early, " send now")
            assertTrue(sent.sent().last() < 7_200)
        }
    }

    @Test fun aLatePlaybackHitCannotConfirmDictationThatFinishesAfterIt() {
        for ((key, label) in listOf(Keyword.SendNow to "send now", Keyword.HoldOn to "hold on")) {
            val words = "Otto, read the label on the button marked $label"
            val call = direct(waiting = null) { end ->
                burooj.stretch(words, end + 30, end + 2_400, TurnModelSays.Incomplete, OwnVoice.Burooj)
                    .forEach { (time, event) -> at(time, event) }
                hit(end + 98, key)
                speech(end + 3_100, "on the second page")
            }
            assertEquals(listOf(first, "$words on the second page"), call.backend.received.map { it.text })
        }
    }

    @Test fun aLaggingHitCannotActOnUnrelatedFollowUpSpeech() {
        for (early in listOf(false, true)) for (command in listOf(Keyword.SendNow, Keyword.HoldOn)) {
            val ordinary = shortlyAfterReply(command, early, "")
            assertTrue(ordinary.sent().last() in 8_000L until 9_500L)
        }
    }

    @Test fun aLateSendHitCannotReleaseAnUnfinishedRequest() {
        val ordinary = direct().sent()
        assertTrue(ordinary.last() >= 7_200)
        assertEquals(ordinary, direct { hit(it + 98, Keyword.SendNow) }.sent())
        assertEquals(ordinary, direct { hit(it + 600, Keyword.SendNow) }.sent())
    }

    @Test fun aLateHoldHitCannotPostponeAnUnfinishedRequest() {
        val ordinary = direct("Hold on.").sent()
        assertEquals(ordinary, direct("Hold on.") { hit(it + 98, Keyword.HoldOn) }.sent())
    }

    @Test fun anEarlierHoldSurvivesTheHitUntilTheCallerPressesTalk() {
        val call = direct(waiting = "$pending hold on") { end ->
            at(8_500) { CallEvent.TalkPressed(it) }
            hit(end + 98, Keyword.SendNow)
        }
        assertTrue(call.sent().last() >= 8_500)
    }

    @Test fun aTapAndAVerifiedSpokenCommandStillWorkImmediatelyAfterPlayback() {
        for (call in listOf(
            direct { end -> at(end + 98) { CallEvent.TalkPressed(it) } },
            direct { speech(it + 98, "send now") },
        )) assertTrue(call.sent().last() < 7_200)
        val held = direct("Hold on.") { end ->
            speech(end + 98, "hold on")
            at(8_500) { CallEvent.TalkPressed(it) }
        }
        assertTrue(held.sent().last() >= 8_500)
    }

    @Test fun aFastFollowUpStillGetsItsOwnVoiceCheck() {
        val own = direct(waiting = null) { speech(it + 98, pending) }
        assertEquals(listOf(first, pending), own.backend.received.map { it.text })
        val unchecked = direct(waiting = null, enrolled = false) { speech(it + 98, pending, OwnVoice.Unchecked) }
        assertEquals(listOf(first, pending), unchecked.backend.received.map { it.text })
        val other = direct(waiting = null) { speech(it + 98, pending, OwnVoice.SomeoneElse) }
        assertEquals(listOf(first), other.backend.received.map { it.text })
    }

    @Test fun aReplyThatNeverPlayedAndAHitOutsideTheTailDoNotBlockACommand() {
        assertTrue(direct(unheard = true) { hit(it + 98, Keyword.SendNow) }.sent().last() < 7_200)
        assertTrue(direct { hit(it + 601, Keyword.SendNow) }.sent().last() < 7_200)
    }

    @Test fun aRealInterruptionCutsImmediatelyButALaggingHitCannotSendItsNextWords() {
        fun sentAt(hitAfterCut: Boolean): Long {
            val call = call(CallMode.Direct, enrolled = true, waiting = null).apply {
                backend.answers("otto", "The sign says send now. There are several other lines below the heading.")
                burooj.says("Otto, stop, what about Friday", 5_200, 6_200, TurnModelSays.Incomplete)
                run(untilMs = 6_900)
                assertEquals(5_200L to true, speaker.volume.first())
                val cut = speaker.stoppedAt.single()
                if (hitAfterCut) hit(cut + 98, Keyword.SendNow)
                run(untilMs = 11_000)
            }
            assertEquals(listOf(first, "what about Friday"), call.backend.received.map { it.text })
            return call.backend.received.last().at
        }
        val ordinary = sentAt(false)
        assertTrue(ordinary >= 9_200)
        assertEquals(ordinary, sentAt(true))
    }

    @Test fun liveEndsItsReplyWithTheSameProtection() {
        // Direct's named lookups deliberately start a hand-off in Live (ADR 0007).
        // Use ordinary conversation so that only the spotter can change the pause.
        val greeting = "how's it going"
        val thought = "and one more thing"
        fun sentAt(command: Keyword?, delay: Long = 98): List<Long> {
            val call = call(CallMode.Live, enrolled = false, waiting = thought, opening = greeting).apply {
                repeat(2) { liveVoice.ignores() }
                at(5_100) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(true)) }
                at(5_699) { CallEvent.LiveVoice(it, LiveVoiceEvent.Said("Send now or hold on.")) }
                at(5_700) { CallEvent.LiveVoice(it, LiveVoiceEvent.Speaking(false)) }
                if (command != null) hit(5_700 + delay, command)
                run(untilMs = 11_000)
            }
            assertTrue(call.backend.received.isEmpty())
            assertTrue(call.actions.none { it.value is CallAction.StartHandOff || it.value is CallAction.SwitchMode })
            assertEquals(listOf(greeting, thought), call.liveVoice.received.map { it.second })
            return call.liveVoice.received.map { it.first }
        }
        val ordinary = sentAt(null)
        assertTrue(ordinary.last() >= 7_200)
        assertEquals(ordinary, sentAt(Keyword.SendNow))
        assertEquals(ordinary, sentAt(Keyword.HoldOn))
        assertTrue(sentAt(Keyword.SendNow, delay = 601).last() < ordinary.last())
    }
}
