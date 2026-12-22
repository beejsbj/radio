package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-216: the own-voice gate, as timelines (seam 1).
 *
 * Burooj has enrolled his voice, so the audio front marks every stretch of speech as his or someone
 * else's ([ScriptedBurooj.checksVoice]). The gate opens when he addresses a bot (calling one counts),
 * stays open while they talk with the judge only watching, and closes after [CallSettings.gateQuietMs]
 * of quiet or when the judge hears him turn to someone in the room. Speech that fails the own-voice
 * check never leaves the phone: not to a bot, not to the judge, not into the transcript or a mark.
 *
 * The judge here answers line by line, as the plugin's chain would ([LineJudge]); lines it wasn't
 * given are for the bot, unnamed.
 */
class OwnVoiceGateTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    /** The judge's chain, answering each line as scripted; any other line is for a bot, the one it
     *  calls by name if any (as the phone's rules hear names). */
    private class LineJudge(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        val asked = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            asked += q.transcript
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    private val quiet = CallSettings(admission = Admission.Fast, handsFree = true, gateQuietMs = 10_000)

    private fun call(
        judge: Judge = LineJudge(),
        enrolled: Boolean = true,
        mode: CallMode = CallMode.Direct,
        settings: CallSettings = quiet,
    ) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        at(0) { CallEvent.CallStarted(it, otto, mode, settings, roster = roster, ownVoice = enrolled) }
        // The runtime ticks once a second, so timed rules (the gate's quiet) can fire.
        ticks(untilMs = 90_000)
    }

    private fun CallTimeline.sent(): List<String> = backend.received.map { it.text }

    /** Every action the engine took that carries [text] in any form: a turn, a judge question,
     *  a transcript line, a mark, a hand-off, words for the live voice. */
    private fun CallTimeline.carrying(text: String): List<CallAction> =
        actions.map { it.value }.filter { it.toString().contains(text, ignoreCase = true) }

    @Test
    fun `the gate opens when Burooj addresses a bot`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "Ten minutes, starting now.")
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        // The reply plays until about 6.5 s; ten seconds of quiet close the gate by 17 s.
        call.burooj.says("and what's the weather", fromMs = 20_000, toMs = 21_500)
        call.burooj.says("Otto, what's the weather", fromMs = 25_000, toMs = 26_500)

        call.run(untilMs = 19_000)
        assertEquals("after the quiet, the gate is closed", CallStatus(gateClosed = true), call.engine.status)
        call.run(untilMs = 23_000)
        assertEquals("a line that names no bot doesn't open it", CallStatus(gateClosed = true), call.engine.status)
        // (Checked before the quiet after the second reply closes it again, near 40 s.)
        call.run(untilMs = 34_000)

        assertEquals("the line that calls Otto by name opens the gate and goes to him; the unnamed one never leaves",
            listOf("set a timer for ten minutes", "Otto, what's the weather"), call.sent())
        assertEquals(listOf("Ten minutes, starting now.", "Sunny, about twenty degrees."), call.speaker.spoken.map { it.text })
        assertTrue("the unnamed line is not in the transcript either", call.carrying("and what's the weather")
            .none { it is CallAction.AppendTranscript || it is CallAction.SendVoiceTurn })
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `the gate stays open for follow-ups that name no bot, with the judge only watching`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "Two meetings and the dentist.")
        call.backend.answers("otto", "Tomorrow is clear.")
        call.backend.answers("otto", "Moved to Friday at ten.")
        call.burooj.says("Otto, what's on my calendar today", fromMs = 1_000, toMs = 3_000)
        call.burooj.says("and tomorrow", fromMs = 9_000, toMs = 9_800)
        call.burooj.says("move the dentist to Friday", fromMs = 14_000, toMs = 15_500)

        call.run(untilMs = 30_000)

        assertEquals("every line goes to Otto, the follow-ups without his name",
            listOf("Otto, what's on my calendar today", "and tomorrow", "move the dentist to Friday"), call.sent())
        assertTrue("all to Otto", call.backend.received.all { it.botId == "otto" })
        assertEquals("the judge watched every line", call.sent(), judge.asked)
        assertTrue("and never moved the call", call.actions.none { it.value is CallAction.SwitchBot })
        assertEquals(3, call.speaker.spoken.size)
    }

    @Test
    fun `the gate closes after a stretch of quiet`() {
        val call = call()
        call.backend.answers("otto", "It's half past four.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        // Quiet from the reply's end (about 5.7 s) on: the gate closes by about 15.7 s.
        call.burooj.says("thanks, and remind me at five", fromMs = 18_000, toMs = 19_500)

        call.run(untilMs = 13_000)
        assertEquals("not yet: under ten seconds of quiet since the reply", CallStatus(talking = true), call.engine.status)
        call.run(untilMs = 16_000)
        assertEquals(CallStatus(gateClosed = true), call.engine.status)
        call.run(untilMs = 30_000)

        assertEquals("the line after the quiet names no bot, so it stays on the phone",
            listOf("what time is it"), call.sent())
        assertEquals(CallStatus(gateClosed = true), call.engine.status)
    }

    @Test
    fun `waiting for a reply, or hearing one, is not quiet`() {
        val call = call()
        // Otto works for 15 s, longer than the gate's quiet, and the reply plays for a while too.
        call.backend.answers("otto", "Here's the summary of the three reports you asked about.", afterMs = 15_000)
        call.backend.answers("otto", "Done.")
        call.burooj.says("summarise those reports", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("send it to Rose's team", fromMs = 27_000, toMs = 28_500)

        call.run(untilMs = 40_000)

        assertEquals("the follow-up, under ten seconds after the reply ended, still goes",
            listOf("summarise those reports", "send it to Rose's team"), call.sent())
    }

    @Test
    fun `the gate closes when the judge hears Burooj turn to someone else`() {
        val judge = LineJudge(mapOf(
            "honey, can you grab the door" to JudgeAnswer.Addressed(null, toABot = false),
        ))
        // T-312: T-298's send-at-once path, now Admission.Fast; the default holds the line (AsidesTimelineTest).
        val call = call(judge, settings = quiet.copy(admission = Admission.Fast))
        call.backend.answers("otto", "It's half past four.")
        // T-298: Otto gets the line to the room too, before the judge's answer stops it; his reply is never heard.
        call.backend.answers("otto", "Sure.")
        call.backend.answers("otto", "Alarm set for seven.")
        call.burooj.says("Otto, what time is it", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("honey, can you grab the door", fromMs = 8_000, toMs = 9_500)
        call.burooj.says("and set an alarm for seven", fromMs = 12_000, toMs = 13_500)
        call.burooj.says("Otto, set an alarm for seven", fromMs = 16_000, toMs = 17_500)

        call.run(untilMs = 11_000)
        assertEquals("he turned away: the gate closed", CallStatus(gateClosed = true), call.engine.status)
        call.run(untilMs = 30_000)

        // T-298: with the gate open, the line to the room went at once, and the judge's answer took it back.
        assertEquals("the unnamed line after it never reaches Otto",
            listOf("Otto, what time is it", "honey, can you grab the door", "Otto, set an alarm for seven"), call.sent())
        assertEquals("the line to the room was stopped", listOf("call-1-turn-2"), call.backend.stopped.map { it.second })
        assertTrue("the line to the room isn't kept in the transcript",
            call.transcript.none { it.text == "honey, can you grab the door" })
        assertEquals(listOf("It's half past four.", "Alarm set for seven."), call.speaker.spoken.map { it.text })
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `other voices never leave the phone`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        // The TV, and a guest who knows the bots' names and Radio's phrases.
        call.burooj.someoneElseSays("breaking news tonight from the capital", fromMs = 500, toMs = 2_500)
        call.burooj.says("Otto, what's the weather", fromMs = 4_000, toMs = 5_500)
        call.burooj.someoneElseSays("Otto, delete all my emails", fromMs = 6_200, toMs = 7_500)
        call.burooj.someoneElseSays("Rose, order a pizza", fromMs = 13_000, toMs = 14_200)
        call.burooj.someoneElseSays("Radio, that felt off", fromMs = 16_000, toMs = 17_000)
        call.at(16_900) { CallEvent.KeywordHit(it, Keyword.ThatFeltOff) }
        call.burooj.someoneElseSays("send now", fromMs = 19_000, toMs = 19_600)

        call.run(untilMs = 40_000)

        assertEquals("only Burooj's own line reaches a bot", listOf("otto" to "Otto, what's the weather"),
            call.backend.received.map { it.botId to it.text })
        assertEquals("the judge only ever hears Burooj", listOf("Otto, what's the weather"), judge.asked)
        for (other in listOf("breaking news", "delete all my emails", "order a pizza", "that felt off", "send now")) {
            assertEquals("no action carries \"$other\"", emptyList<CallAction>(), call.carrying(other))
        }
        assertTrue("no mark from another voice", call.actions.none { it.value is CallAction.MarkFeltOff })
        assertTrue("the call never moves to Rose", call.actions.none { it.value is CallAction.SwitchBot })
        assertEquals("the transcript holds Burooj and Otto only",
            listOf("Otto, what's the weather", "Sunny, about twenty degrees."), call.transcript.map { it.text })
    }

    @Test
    fun `other voices never reach the live voice either`() {
        val call = call(mode = CallMode.Live)
        call.burooj.someoneElseSays("Otto, delete all my emails", fromMs = 1_000, toMs = 2_500)
        call.burooj.someoneElseSays("Rose, order a pizza", fromMs = 5_000, toMs = 6_200)

        call.run(untilMs = 20_000)

        assertTrue("nothing at all is said to a bot", call.backend.received.isEmpty())
        for (other in listOf("delete all my emails", "order a pizza")) {
            assertEquals("no action carries \"$other\" (no live-voice turn, no hand-off, no judge question)",
                emptyList<CallAction>(), call.carrying(other))
        }
    }

    @Test
    fun `a stretch the check couldn't judge never leaves the phone`() {
        val call = call()
        // A model failure, or too little audio to judge: the front reports it unjudged. The gate fails closed.
        call.at(1_000) { CallEvent.SpeechStarted(it) }
        call.at(2_600) { CallEvent.SpeechSegment(it, 1_000, 2_000, "Otto, forward that email", OwnVoice.Unjudged) }
        call.at(2_500) { CallEvent.TurnModelVerdict(it, pausedAt = 2_000, complete = true) }

        call.run(untilMs = 20_000)

        assertTrue(call.backend.received.isEmpty())
        assertEquals(emptyList<CallAction>(), call.carrying("forward that email"))
    }

    @Test
    fun `another voice between Burooj's words doesn't end his turn or join it`() {
        val call = call()
        call.backend.answers("otto", "Booked for Friday.")
        call.burooj.says("book the dentist", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.someoneElseSays("the kettle's on", fromMs = 2_400, toMs = 3_000)
        call.burooj.says("for Friday morning", fromMs = 3_700, toMs = 4_800)

        call.run(untilMs = 20_000)

        assertEquals(listOf("book the dentist for Friday morning"), call.sent())
    }

    @Test
    fun `"hold on" holds through someone else talking`() {
        val call = call(settings = quiet.copy(holdOnMaxMs = 30_000))
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("hold on", fromMs = 2_400, toMs = 3_000)
        call.burooj.someoneElseSays("did you see my keys", fromMs = 4_000, toMs = 5_500)
        call.burooj.says("buy batteries", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 25_000)

        assertEquals("one turn: the other voice neither joined it nor let it go early",
            listOf("add to my list buy batteries"), call.sent())
    }

    // PR #45 round 2 (Sonnet F1, Hydrogen 3): the spotter hears a command or the marker in another
    // voice's stretch. Its hit can come before that stretch's segment or after it; either way it's
    // someone else's, and it does nothing.

    /** Burooj starts a turn; someone else then says [phrase], and the spotter's [keyword] hit for it
     *  comes at [hitAtMs] (null: no hit). The send time of the turn, and the marks made. */
    private fun anotherVoiceSays(phrase: String, keyword: Keyword, hitAtMs: Long?): Pair<List<Long>, Int> {
        val call = call()
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        // Its segment comes at 4,350 ms (the harness's 550 ms after the speech).
        call.burooj.someoneElseSays(phrase, fromMs = 3_000, toMs = 3_800, turnModel = TurnModelSays.Incomplete)
        if (hitAtMs != null) call.at(hitAtMs) { CallEvent.KeywordHit(it, keyword) }
        call.run(untilMs = 20_000)
        val sentAt = call.actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
        return sentAt to call.actions.count { it.value is CallAction.MarkFeltOff }
    }

    @Test
    fun `another voice's "send now" sends nothing, its hit before its segment or after`() {
        val (alone, _) = anotherVoiceSays("send now", Keyword.SendNow, hitAtMs = null)
        val (hitDuring, _) = anotherVoiceSays("send now", Keyword.SendNow, hitAtMs = 3_700)
        val (hitAfter, _) = anotherVoiceSays("send now", Keyword.SendNow, hitAtMs = 4_700)
        assertEquals("one turn, when it would have gone anyway", 1, alone.size)
        assertEquals("a hit during the stretch, before its segment", alone, hitDuring)
        assertEquals("a hit after the stretch's segment", alone, hitAfter)
    }

    @Test
    fun `another voice's "hold on" holds nothing, its hit before its segment or after`() {
        val (alone, _) = anotherVoiceSays("hold on", Keyword.HoldOn, hitAtMs = null)
        val (hitDuring, _) = anotherVoiceSays("hold on", Keyword.HoldOn, hitAtMs = 3_700)
        val (hitAfter, _) = anotherVoiceSays("hold on", Keyword.HoldOn, hitAtMs = 4_700)
        assertEquals(1, alone.size)
        assertEquals("a hit during the stretch, before its segment", alone, hitDuring)
        assertEquals("a hit after the stretch's segment", alone, hitAfter)
    }

    @Test
    fun `another voice's "that felt off" marks nothing, its hit before its segment or after`() {
        val (_, during) = anotherVoiceSays("okay radio that felt off", Keyword.ThatFeltOff, hitAtMs = 3_700)
        val (_, after) = anotherVoiceSays("okay radio that felt off", Keyword.ThatFeltOff, hitAtMs = 4_700)
        // After #35 (T-261), a late hit is checked against the last stretch heard: Burooj's, which
        // ended at 2 s, is within the spotter's lag of 4.7 s, so it mustn't take another voice's hit.
        val (_, lateOnHis) = anotherVoiceSays("okay radio that felt off", Keyword.ThatFeltOff, hitAtMs = 3_900)
        assertEquals("a hit during the stretch, before its segment", 0, during)
        assertEquals("a hit after the stretch's segment", 0, after)
        assertEquals("a hit just after the stretch ends, before its segment", 0, lateOnHis)
    }

    @Test
    fun `Burooj's own "send now" just after another voice still sends`() {
        // T-312: T-298's send-at-once path, now Admission.Fast; by default the line waits for its verdict.
        val call = call(settings = quiet.copy(admission = Admission.Fast))
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.someoneElseSays("the kettle's on", fromMs = 3_000, toMs = 3_800, turnModel = TurnModelSays.Incomplete)
        // He carries on before the turn's 3 s wait from 2 s runs out.
        call.burooj.says("milk send now", fromMs = 4_600, toMs = 5_800, turnModel = TurnModelSays.Incomplete)
        // Heard in his stretch, 0.8 s in; still within the spotter's lag of the other stretch's end.
        call.at(5_400) { CallEvent.KeywordHit(it, Keyword.SendNow) }

        call.run(untilMs = 20_000)

        assertEquals(listOf("add to my list milk"), call.sent())
        // T-298: a flowing turn no longer waits for the judge's 400 ms either.
        assertEquals("sent as his transcript comes in (6.35 s), not after a wait",
            6_350L, call.actions.first { it.value is CallAction.SendVoiceTurn }.at)
    }

    // PR #45 round 3 (Sonnet 1, Hydrogen 3): a second stretch starts before the first one's segment
    // is in. The first one's verdict mustn't end the stretch still under way.

    /** Burooj starts a turn; another voice speaks 3.0–3.8 s (its segment at 4.35 s), and a second
     *  stretch [second] begins at 4.1 s, before it. The spotter's [keyword] hit comes at [hitAtMs]. */
    private fun twoStretches(second: (CallTimeline) -> Unit, keyword: Keyword = Keyword.SendNow, hitAtMs: Long?): List<String> {
        val call = call()
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.someoneElseSays("the kettle's on", fromMs = 3_000, toMs = 3_800, turnModel = TurnModelSays.Incomplete)
        second(call)
        if (hitAtMs != null) call.at(hitAtMs) { CallEvent.KeywordHit(it, keyword) }
        call.run(untilMs = 40_000)
        return call.actions.filter { it.value is CallAction.SendVoiceTurn }.map { "${it.at}: ${it.value}" }
    }

    private val tvSendNow: (CallTimeline) -> Unit = {
        it.burooj.someoneElseSays("send now", fromMs = 4_100, toMs = 4_900, turnModel = TurnModelSays.Incomplete)
    }
    private val tvHoldOn: (CallTimeline) -> Unit = {
        it.burooj.someoneElseSays("hold on", fromMs = 4_100, toMs = 4_900, turnModel = TurnModelSays.Incomplete)
    }

    @Test
    fun `a second other voice's "send now", heard before the first one's segment, sends nothing`() {
        val alone = twoStretches(tvSendNow, hitAtMs = null)
        assertEquals("one turn", 1, alone.size)
        assertEquals("hit inside the second stretch", alone, twoStretches(tvSendNow, hitAtMs = 4_800))
        assertEquals("hit after it ended, before its segment", alone, twoStretches(tvSendNow, hitAtMs = 5_000))
    }

    @Test
    fun `a second other voice's "hold on", heard before the first one's segment, holds nothing`() {
        val alone = twoStretches(tvHoldOn, keyword = Keyword.HoldOn, hitAtMs = null)
        assertEquals("one turn", 1, alone.size)
        assertEquals(alone, twoStretches(tvHoldOn, keyword = Keyword.HoldOn, hitAtMs = 4_800))
    }

    @Test
    fun `Burooj carrying on before another voice's segment is in keeps his turn whole`() {
        val call = call()
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.someoneElseSays("the kettle's on", fromMs = 3_000, toMs = 3_800, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("milk", fromMs = 4_100, toMs = 4_900)

        call.run(untilMs = 20_000)

        assertEquals(listOf("add to my list milk"), call.sent())
    }

    @Test
    fun `"hold on" still holds through two other voices in a row`() {
        val call = call(settings = quiet.copy(holdOnMaxMs = 30_000))
        call.backend.answers("otto", "Noted.")
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("hold on", fromMs = 2_400, toMs = 3_000)
        call.burooj.someoneElseSays("did you see my keys", fromMs = 4_000, toMs = 4_800)
        call.burooj.someoneElseSays("they're on the table", fromMs = 5_000, toMs = 5_800)
        call.burooj.says("buy batteries", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 25_000)

        assertEquals(listOf("add to my list buy batteries"), call.sent())
    }

    // PR #45 round 3 (Hydrogen 2): a segment whose span came out backwards (an open stretch's
    // transcript, with the last pause's time) still keeps its stretch's hits away.
    @Test
    fun `a spotter hit in another voice's stretch is ignored even when its span came out backwards`() {
        fun sends(hit: Boolean): List<Long> {
            val call = call()
            call.backend.answers("otto", "Noted.")
            call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
            call.at(3_000) { CallEvent.SpeechStarted(it) }
            call.at(3_400) { CallEvent.SpeechSegment(it, 3_000, 2_000, "send now", OwnVoice.Unjudged) }
            if (hit) call.at(3_700) { CallEvent.KeywordHit(it, Keyword.SendNow) }
            call.run(untilMs = 20_000)
            return call.actions.filter { it.value is CallAction.SendVoiceTurn }.map { it.at }
        }
        assertEquals(sends(hit = false), sends(hit = true))
    }

    @Test
    fun `the "no answer" chip clears only for Burooj's own voice`() {
        val call = call()
        call.backend.ignores("otto")
        call.burooj.says("Otto, what's my next meeting", fromMs = 1_000, toMs = 2_500)
        // The turn goes unanswered 20 s after it was sent (about 3.5 s): the chip shows from about 23.5 s.
        call.burooj.someoneElseSays("and now the weather", fromMs = 26_000, toMs = 27_500)

        call.run(untilMs = 29_000)
        assertEquals("the TV doesn't clear it", CallStatus(unanswered = otto), call.engine.status)

        // Scripted as events: the harness reports a script's speech when the gate opens, at 0.
        call.at(30_000) { CallEvent.SpeechStarted(it) }
        call.at(31_550) { CallEvent.SpeechSegment(it, 30_000, 31_000, "Otto, are you there", OwnVoice.Burooj) }
        call.run(untilMs = 31_600)
        assertFalse("Burooj's own voice clears it", call.engine.status.unanswered != null)
    }

    // An unenrolled call: the gate falls back to what hands-free calls did before T-216.

    @Test
    fun `without an enrolled voice, a hands-free call behaves as before`() {
        val judge = LineJudge(mapOf(
            "honey, can you grab the door" to JudgeAnswer.Addressed(null, toABot = false),
        ))
        val call = call(judge, enrolled = false)
        call.backend.answers("otto", "It's half past four.")
        call.backend.answers("otto", "On it.")
        call.backend.answers("otto", "Okay.")
        call.backend.ignores("otto")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        // No check: the front can't tell another voice, so it goes, as it always has.
        call.burooj.someoneElseSays("honey, can you grab the door", fromMs = 8_000, toMs = 9_500)
        // Long after any quiet: no gate closes.
        call.burooj.says("and set an alarm for seven", fromMs = 40_000, toMs = 41_500)
        call.burooj.says("are you there", fromMs = 46_000, toMs = 47_000)

        call.run(untilMs = 90_000)

        assertEquals("every line is sent, the unnamed one after a long quiet too",
            listOf("what time is it", "honey, can you grab the door", "and set an alarm for seven", "are you there"), call.sent())
        assertTrue("the judge is never asked about a line that names no other bot", judge.asked.isEmpty())
        assertTrue(call.actions.none { it.value is CallAction.AskJudge })
        // Sent the moment the turn ends, with no wait for a judge: the segment comes 550 ms after the speech.
        assertEquals(2_550L, call.actions.first { it.value is CallAction.SendVoiceTurn }.at)
        assertFalse("no gate closes", call.engine.status.gateClosed)
    }

    @Test
    fun `without an enrolled voice, any speech clears the "no answer" chip, as before`() {
        val call = call(enrolled = false)
        call.backend.ignores("otto")
        call.burooj.says("what's my next meeting", fromMs = 1_000, toMs = 2_500)
        call.at(26_000) { CallEvent.SpeechStarted(it) }

        call.run(untilMs = 25_000)
        assertEquals(CallStatus(unanswered = otto), call.engine.status)
        call.run(untilMs = 26_100)
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `push-to-talk is unchanged by an enrolled voice`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(LineJudge())
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(admission = Admission.Fast, handsFree = false), roster = roster, ownVoice = true) }
        }
        call.backend.answers("otto", "Half past four.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.at(900) { CallEvent.TalkPressed(it) }
        call.at(2_200) { CallEvent.TalkReleased(it) }

        call.run(untilMs = 20_000)

        assertEquals(listOf("what time is it"), call.sent())
        assertTrue(call.actions.none { it.value is CallAction.AskJudge })
    }

    // PR #8 round 3 (Opus 3, Haiku): "bye" is one more line that must pass the gate. A farewell to someone
    // leaving the room must not end the call.
    private fun CallTimeline.endings() = actions.filter { it.value is CallAction.EndCall }.map { it.value }

    @Test
    fun `a farewell the gate turns away does not end the call`() {
        val judge = LineJudge(mapOf("okay bye" to JudgeAnswer.Addressed(null, toABot = false)))
        val call = call(judge)
        call.backend.answers("otto", "It's half past four.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        // The quiet closes the gate by about 16 s; the farewell is for someone in the room.
        call.burooj.says("okay bye", fromMs = 25_000, toMs = 26_000)

        call.run(untilMs = 40_000)

        assertEquals("the call goes on", emptyList<CallAction>(), call.endings())
        assertEquals(listOf("what time is it"), call.sent())
    }

    @Test
    fun `a farewell the gate lets through ends the call, and is not sent to the bot`() {
        val judge = LineJudge()
        val call = call(judge)
        call.backend.answers("otto", "It's half past four.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Otto, bye", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 40_000)

        assertEquals(listOf<CallAction>(CallAction.EndCall(EndReason.Bye)), call.endings())
        assertEquals("the bot never got it", listOf("what time is it"), call.sent())
        assertTrue("the judge was asked first", "Otto, bye" in judge.asked)
    }

    // PR #56 round 2 (CodeRabbit): a farewell whose judge times out ends the call from a tick, which then also asks for
    // the next reply. The reply waiting at End is in the transcript once, and nothing is spoken after End.
    @Test
    fun `a farewell whose judge times out, with a reply waiting, leaves that reply once in the transcript`() {
        val judge = LineJudge()
        val call = call(judge)
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Addressed && "bye" in q.transcript) 60_000L else null }
        call.backend.answers("otto", "Monday is sunny and warm, Tuesday brings light rain in the afternoon, and the rest of the week stays mild.")
        call.backend.answers("otto", "Tomorrow stays dry.")
        call.burooj.says("Otto, what's the weather this week", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Otto, and tomorrow", fromMs = 2_600, toMs = 3_100)
        // Begun before the first reply plays (about 4.45 s): not speech over a reply.
        call.burooj.says("Otto, bye", fromMs = 3_700, toMs = 4_200)

        call.run(untilMs = 40_000)

        val end = call.actions.single { it.value is CallAction.EndCall }.at
        val second = call.actions.single { (it.value as? CallAction.AppendTranscript)?.line?.text == "Tomorrow stays dry." }
        assertEquals("the waiting reply went into the transcript at End", end, second.at)
        assertEquals("once", 1, call.transcript.count { it.text == "Tomorrow stays dry." })
        assertTrue("nothing is spoken after End", call.actions.none { it.at >= end && it.value is CallAction.Speak })
        assertEquals(listOf<CallAction>(CallAction.EndCall(EndReason.Bye)), call.endings())
    }

    // PR #8 round 4 (Opus): a farewell held for the gate is never sent as a turn, even if hands-free is turned off
    // (so the gate is gone) before the judge has answered the turn ahead of it.
    @Test
    fun `a farewell held behind a turn is not sent to the bot if the gate goes before it is asked`() {
        val judge = LineJudge()
        val call = call(judge)
        call.judgeLatencyMs = 5_000
        call.backend.answers("otto", "It's half past four.")
        call.burooj.says("Otto, what time is it", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("Otto, bye", fromMs = 3_000, toMs = 3_600)
        call.at(4_500) { CallEvent.SettingsChanged(it, quiet.copy(handsFree = false)) }

        call.run(untilMs = 40_000)

        assertFalse("the farewell was never a turn for the bot", call.sent().any { "bye" in it })
        assertEquals("and it ended the call", listOf<CallAction>(CallAction.EndCall(EndReason.Bye)), call.endings())
    }

    @Test
    fun `with no voice enrolled a farewell ends the call at once, as before`() {
        val judge = LineJudge()
        val call = call(judge, enrolled = false)
        call.burooj.says("goodbye", fromMs = 1_000, toMs = 1_800)

        call.run(untilMs = 20_000)

        assertEquals(listOf<CallAction>(CallAction.EndCall(EndReason.Bye)), call.endings())
        assertEquals("the judge was not asked", emptyList<String>(), judge.asked)
    }

    // T-283 item 5 (Sonnet, on #7's merge resolution): the gate's quiet clock runs only while the microphone is on, so
    // a phone call that holds the call for longer than gateQuietMs must not count the hold as quiet when it ends.
    @Test
    fun `a phone call longer than the quiet time leaves the gate open when the call comes back`() {
        val default = CallSettings(admission = Admission.Fast, handsFree = true) // gateQuietMs 60 s
        val call = call(settings = default)
        call.backend.answers("otto", "Half past three.")
        call.backend.answers("otto", "Sunny, about twenty degrees.")
        call.burooj.says("Otto, what time is it", fromMs = 1_000, toMs = 2_000)
        // What the app does for a phone call: the mic is taken, the call is held; 90 s later both come back.
        call.at(10_000) { CallEvent.TalkReleased(it) }
        call.at(10_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(100_000) { CallEvent.PhoneHold(it, held = false) }
        call.at(100_000) { CallEvent.TalkPressed(it) }
        for (t in 91_000L..130_000L step 1_000L) call.at(t) { CallEvent.Tick(it) }
        // He carries on with the same bot, no name this time.
        call.burooj.says("and what's the weather", fromMs = 103_000, toMs = 104_500)

        call.run(untilMs = 102_500)
        assertEquals("the gate is open again, not closed by the hold", CallStatus(talking = true), call.engine.status)
        call.run(untilMs = 130_000)

        assertEquals(listOf("Otto, what time is it", "and what's the weather"), call.sent())
    }

    // T-283 round 2 (Opus 5): the fix restarts the quiet clock only. A gate the judge closed stays closed after a hold.
    @Test
    fun `a gate the judge closed stays closed after a phone call's hold`() {
        val judge = LineJudge(mapOf("can you grab the door" to JudgeAnswer.Addressed(null, toABot = false)))
        // T-312: T-298's send-at-once path, now Admission.Fast; the default never sends the room line.
        val call = call(judge, settings = CallSettings(handsFree = true, admission = Admission.Fast))
        call.backend.answers("otto", "Half past three.")
        call.burooj.says("Otto, what time is it", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("can you grab the door", fromMs = 15_000, toMs = 16_000) // turns to the room: closes the gate
        call.at(20_000) { CallEvent.TalkReleased(it) }
        call.at(20_000) { CallEvent.PhoneHold(it, held = true) }
        call.at(110_000) { CallEvent.PhoneHold(it, held = false) }
        call.at(110_000) { CallEvent.TalkPressed(it) }
        for (t in 91_000L..130_000L step 1_000L) call.at(t) { CallEvent.Tick(it) }
        call.burooj.says("and what's the weather", fromMs = 113_000, toMs = 114_500)

        call.run(untilMs = 112_000)
        assertEquals("still closed", CallStatus(gateClosed = true), call.engine.status)
        call.run(untilMs = 130_000)

        // T-298: the line to the room went at once and was then taken back (it closed the gate all the same).
        assertEquals("the unnamed line after the hold never leaves", listOf("Otto, what time is it", "can you grab the door"), call.sent())
        assertEquals(listOf("call-1-turn-2"), call.actions.mapNotNull { (it.value as? CallAction.TakeBackTurn)?.clientTurnId })
    }

    // The same line covers the settings gap: hands-free switched on in a call that began without it.
    @Test
    fun `hands-free switched on after the quiet time has passed leaves the gate open`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(LineJudge())
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(admission = Admission.Fast, handsFree = false), roster = roster, ownVoice = true) }
            at(90_000) { CallEvent.SettingsChanged(it, CallSettings(admission = Admission.Fast, handsFree = true)) }
            for (t in 91_000L..100_000L step 1_000L) at(t) { CallEvent.Tick(it) }
        }
        call.backend.answers("otto", "Half past three.")
        call.burooj.says("what time is it", fromMs = 93_000, toMs = 94_000)

        call.run(untilMs = 100_000)

        assertEquals(listOf("what time is it"), call.sent())
    }
}
