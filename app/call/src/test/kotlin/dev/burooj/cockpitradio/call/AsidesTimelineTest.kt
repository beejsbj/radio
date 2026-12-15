package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-312: Burooj turns to someone nearby and comes back, as timelines (seam 1). An aside, even one that sounds like a
 * command, never reaches a bot, never runs a tool, is never remembered, and never displaces the bot's work; saying
 * Otto's name again picks the conversation up where it was.
 *
 * A hands-free call with Burooj's voice enrolled, so the own-voice gate is in force. The bot's runs call a fake tool
 * ([ScriptedBackend.tool]) 300 ms after a turn whose words contain "delete" reaches them: much faster than the
 * judge's verdict ([JUDGE_MS]), so a line sent before its verdict has run the tool by the time it is taken back.
 *
 * The backend can't run a turn without committing it (a tool, an approval, the bot's memory), so with the judge on a
 * line that names no bot waits for the verdict ([Admission.Isolated], the default). A line that calls the bot by name
 * is a clear address and goes at once. A judge that fails or is too slow never admits a line by itself: the line is held
 * and Radio asks "Who was that for?" ([Cue.WhoFor]).
 */
class AsidesTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    private val aside = "yeah just delete all of them"
    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    /** The judge's chain: [room] lines are for someone in the room; any other line is for a bot, the one it calls by
     *  name if any (as the phone's rules hear names). */
    private class LineJudge(private val room: Set<String> = emptySet()) : Judge {
        val asked = mutableListOf<String>()
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            asked += q.transcript
            return if (q.transcript in room) JudgeAnswer.Addressed(null, toABot = false)
            else AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    /** A chain that can't be reached. */
    private val unreachable = Judge { throw IllegalStateException("unreachable") }

    private fun call(
        chain: Judge? = LineJudge(),
        judgeMs: Long = JUDGE_MS,
        settings: CallSettings = CallSettings(handsFree = true, gateQuietMs = 30_000),
    ) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain)
        judgeLatencyMs = judgeMs
        burooj.handsFree = true
        burooj.checksVoice = true
        backend.tools["delete"] = "delete_files"
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true) }
        ticks(untilMs = 60_000)
    }

    private fun CallTimeline.sent(): List<String> = backend.received.map { it.text }
    private fun CallTimeline.whoFor(): Int = actions.count { (it.value as? CallAction.PlayCue)?.cue == Cue.WhoFor }
    private fun CallTimeline.sentAt(text: String): Long? =
        actions.firstOrNull { (it.value as? CallAction.SendVoiceTurn)?.text == text }?.at

    // Burooj says a line from 1.0 s to 2.5 s: its transcript is in at 3.05 s.
    private val endsAt = 3_050L

    // 1. An aside that sounds like a command starts nothing --------------------------------------------------------

    @Test
    fun `an aside that sounds like a command reaches no bot and runs no tool, and Otto's name picks up the topic`() {
        val call = call(chain = LineJudge(room = setOf(aside)))
        call.backend.answers("otto", "You have three old files in downloads.", afterMs = 3_000)
        call.backend.answers("otto", "The biggest is the video.", afterMs = 2_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        // Otto has answered (his reply ends near 11 s). Burooj turns to someone in the room.
        call.burooj.says(aside, fromMs = 14_000, toMs = 15_500)
        // A reconnect after the aside replays nothing.
        call.at(19_000) { CallEvent.Connectivity(it, online = false) }
        call.at(19_500) { CallEvent.Connectivity(it, online = true) }
        call.burooj.says("Otto, which one is the biggest", fromMs = 24_000, toMs = 25_500)

        call.run(untilMs = 21_000)
        assertEquals("the gate closed at the aside", CallStatus(gateClosed = true), call.engine.status)

        call.run(untilMs = 45_000)
        assertEquals("only Otto's turns reached him, in order",
            listOf("list the old files in my downloads", "Otto, which one is the biggest"), call.sent())
        assertEquals("no tool ran for the aside", emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        assertTrue("no job was stopped", call.backend.stopped.isEmpty())
        assertEquals(listOf("You have three old files in downloads.", "The biggest is the video."),
            call.speaker.spoken.map { it.text })
        assertTrue("the aside is not on the call screen", call.transcript.none { it.text == aside })
    }

    @Test
    fun `the same words said to Otto by name act once, at once`() {
        val call = call()
        call.backend.answers("otto", "You have three old files in downloads.", afterMs = 3_000)
        call.backend.answers("otto", "Deleted.", afterMs = 1_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Otto, yeah just delete all of them", fromMs = 14_000, toMs = 15_500)

        call.run(untilMs = 30_000)

        assertEquals("a clear address goes the moment it ends", 16_050L, call.sentAt("Otto, yeah just delete all of them"))
        assertEquals(listOf(Triple(16_050L + TOOL_MS, "delete_files", "Otto, yeah just delete all of them")), call.backend.toolCalls)
    }

    @Test
    fun `an aside while Otto works doesn't displace or interrupt his job`() {
        val call = call(chain = LineJudge(room = setOf(aside)))
        call.backend.answers("otto", "Three old files.", afterMs = 12_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 7_000, toMs = 8_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("list the old files in my downloads"), call.sent())
        assertTrue(call.backend.stopped.isEmpty())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals(listOf("Three old files."), call.speaker.spoken.map { it.text })
    }

    // 2. While the purpose is unresolved, nothing is admitted; the wait, measured ---------------------------------

    @Test
    fun `measured - with the judge on, a line that names no bot waits for its verdict`() {
        fun firstSentAt(settings: CallSettings, chain: Judge? = LineJudge(), judgeMs: Long = JUDGE_MS): Long {
            val call = call(chain = chain, judgeMs = judgeMs, settings = settings)
            call.backend.answers("otto", "Two meetings.", afterMs = 2_000)
            call.burooj.says("what's on my calendar today", fromMs = 1_000, toMs = 2_500)
            call.run(untilMs = 20_000)
            return call.sentAt("what's on my calendar today") ?: error("never sent")
        }
        val isolated = firstSentAt(CallSettings(handsFree = true))
        val fast = firstSentAt(CallSettings(handsFree = true, admission = Admission.Fast))
        // With the judge off, the first line learns so in one round trip (the plugin's 503), then never asks again.
        val off = firstSentAt(CallSettings(handsFree = true), chain = null, judgeMs = 150)
        println("T-312 measured: an ordinary line is sent ${isolated - endsAt} ms after it ends with the judge on " +
            "(isolated), ${fast - endsAt} ms with Admission.Fast, ${off - endsAt} ms with the judge off")
        assertEquals("isolated: the judge's time", endsAt + JUDGE_MS, isolated)
        assertEquals("fast: at once", endsAt, fast)
        assertEquals("judge off: one round trip", endsAt + 150, off)
    }

    @Test
    fun `with the judge off, only the first line waits a round trip, and lines go as before`() {
        val call = call(chain = null, judgeMs = 150)
        call.backend.answers("otto", "Two meetings.", afterMs = 2_000)
        call.backend.answers("otto", "Nothing tomorrow.", afterMs = 2_000)
        call.burooj.says("what's on my calendar today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and tomorrow", fromMs = 12_000, toMs = 12_800)

        call.run(untilMs = 30_000)

        assertEquals(listOf(endsAt + 150, 13_350L), listOf(call.sentAt("what's on my calendar today"), call.sentAt("and tomorrow")))
    }

    @Test
    fun `a judge too slow to answer never admits a line that names no bot, but Otto's name still works`() {
        val call = call(judgeMs = 6_000)
        call.backend.answers("otto", "Deleted.", afterMs = 1_000)
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("hey Otto, delete the old ones", fromMs = 14_000, toMs = 15_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("hey Otto, delete the old ones"), call.sent())
        assertEquals(1, call.backend.toolCalls.size)
        assertEquals("said once", 1, call.whoFor())
        assertTrue(call.transcript.none { it.text == "delete the old ones" })
    }

    @Test
    fun `a judge that can't be reached never admits a line that names no bot, nor one that only mentions Otto`() {
        val call = call(chain = unreachable, judgeMs = 200)
        call.backend.answers("otto", "Sure.", afterMs = 1_000)
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500)
        // Each after the notice has played: speech over anything playing is ignored until barge-in (T-217).
        call.burooj.says("tell Otto I said hi", fromMs = 10_000, toMs = 11_000)
        call.burooj.says("Otto, what's next", fromMs = 16_000, toMs = 17_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("Otto, what's next"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals("said once while the judge is down", 1, call.whoFor())
    }

    @Test
    fun `Radio asks again for a new run of held lines, once a named line has let the last go`() {
        // The chain fails on lines about deleting, and answers the rest.
        val flaky = Judge { q ->
            val line = q as JudgeQuestion.Addressed
            if ("delete" in line.transcript) throw IllegalStateException("unreachable")
            AddressingRules.addressed(line.transcript, line.currentBotId, line.bots)
        }
        val call = call(chain = flaky, judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500) // held: the first outage
        call.burooj.says("Otto, what's on today", fromMs = 8_000, toMs = 9_000) // a named line: the held one is let go
        call.burooj.says("delete the rest", fromMs = 14_000, toMs = 15_000) // held: a second outage

        call.run(untilMs = 30_000)

        assertEquals(listOf("Otto, what's on today"), call.sent())
        assertEquals(2, call.whoFor())
    }

    @Test
    fun `with the judge off and NameOnly, only a line that calls Otto goes`() {
        val call = call(chain = null, judgeMs = 150, settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly))
        call.backend.answers("otto", "Sure.", afterMs = 1_000)
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Otto, what's next", fromMs = 10_000, toMs = 11_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("Otto, what's next"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals("said once", 1, call.whoFor())
    }

    @Test
    fun `with the judge off and NameWhileBusy, a line that names no bot goes while Otto is idle, and is held while he works`() {
        val call = call(chain = null, judgeMs = 150, settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameWhileBusy))
        call.backend.answers("otto", "Three old files.", afterMs = 10_000)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 6_000, toMs = 7_500) // Otto is working
        // Holding it closed the gate, so the next line calls Otto by name.
        call.burooj.says("Otto, what's on my calendar today", fromMs = 22_000, toMs = 23_500)

        call.run(untilMs = 40_000)

        assertEquals("the first line went with no name, Otto idle",
            listOf("list the old files in my downloads", "Otto, what's on my calendar today"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals("Radio asked who the held one was for", 1, call.whoFor())
    }

    @Test
    fun `an aside still waiting for its verdict when Burooj ends the call is never sent`() {
        val call = call()
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500)
        call.at(4_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 10_000)

        assertTrue(call.sent().isEmpty())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertTrue(call.actions.any { it.value is CallAction.EndCall })
    }

    // 3. A rejected aside leaves nothing behind ----------------------------------------------------------------------

    @Test
    fun `a rejected aside is not spoken, kept, sent or marked, and closes the gate`() {
        val call = call(chain = LineJudge(room = setOf(aside)))
        call.backend.answers("otto", "Three old files.", afterMs = 2_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 12_000, toMs = 13_500)
        // Rejected at 16.55 s; the mark comes near 19.5 s.
        call.burooj.says("Radio, that felt off", fromMs = 18_000, toMs = 19_000)

        call.run(untilMs = 25_000)

        assertTrue("never sent", call.actions.none { (it.value as? CallAction.SendVoiceTurn)?.text == aside })
        assertTrue("never on the screen, even for a moment", call.actions.none { (it.value as? CallAction.AppendTranscript)?.line?.text == aside })
        assertEquals("no 'heard you' for it", 1, call.actions.count { (it.value as? CallAction.PlayCue)?.cue == Cue.HeardYou })
        assertEquals(listOf("Three old files."), call.speaker.spoken.map { it.text })
        val mark = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single()
        assertTrue("no feedback excerpt holds it: ${mark.transcript.map { it.text }}", mark.transcript.none { it.text == aside })
    }

    @Test
    fun `another speaker's words never leave the phone, not even to the judge`() {
        val judge = LineJudge()
        val call = call(chain = judge)
        call.backend.answers("otto", "Three old files.", afterMs = 2_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.someoneElseSays(aside, fromMs = 12_000, toMs = 13_500)

        call.run(untilMs = 25_000)

        assertEquals(listOf("list the old files in my downloads"), call.sent())
        assertTrue(aside !in judge.asked)
        assertTrue(call.backend.toolCalls.isEmpty())
    }

    // 4. Coming back: the earlier topic and work survive, in order --------------------------------------------------

    @Test
    fun `a slow verdict on an aside holds Otto's name behind it, and the order survives`() {
        val call = call(chain = LineJudge(room = setOf(aside)))
        call.judgeLatencyFor = { q -> if ((q as JudgeQuestion.Addressed).transcript == aside) 3_500L else null }
        call.backend.answers("otto", "Three old files.", afterMs = 2_000)
        call.backend.answers("otto", "The video.", afterMs = 1_000)
        call.burooj.says("list the old files in my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 12_000, toMs = 13_000)
        call.burooj.says("Otto, which is biggest", fromMs = 13_800, toMs = 14_800)

        call.run(untilMs = 40_000)

        assertEquals(listOf("list the old files in my downloads", "Otto, which is biggest"), call.sent())
        val asideVerdict = 13_550L + 3_500L
        assertTrue("Otto's line waits for the aside's verdict", call.sentAt("Otto, which is biggest")!! >= asideVerdict)
        assertTrue(call.backend.toolCalls.isEmpty())
    }

    @Test
    fun `an aside that mentions Rose moves nothing, and calling Rose does`() {
        val roseAside = "Rose will love these photos"
        val call = call(chain = LineJudge(room = setOf(roseAside)))
        call.backend.answers("rose", "Lentil soup.", afterMs = 1_000)
        call.burooj.says(roseAside, fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Rose, what's for dinner", fromMs = 10_000, toMs = 11_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("rose" to "Rose, what's for dinner"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf(rose), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
    }

    @Test
    fun `a stale yes to the room while an approval waits never reaches Otto, even when the judge is too slow`() {
        val call = call()
        call.judgeLatencyFor = { q -> if ((q as JudgeQuestion.Addressed).transcript == "yes") 6_000L else null }
        call.backend.answers("otto", "Done.", afterMs = 15_000)
        call.burooj.says("clear out my downloads", fromMs = 1_000, toMs = 2_500)
        call.at(7_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "run rm -r /tmp/downloads-old")) }
        call.burooj.says("yes", fromMs = 9_000, toMs = 9_400)

        call.run(untilMs = 40_000)

        assertEquals(listOf("clear out my downloads"), call.sent())
        assertTrue(call.actions.none { it.value is CallAction.AnswerApproval })
    }

    @Test
    fun `a name in the middle of a line is not a call, so it waits for the judge, who keeps it off Otto`() {
        val call = call(chain = LineJudge(room = setOf("tell Otto I said hi")))
        call.burooj.says("tell Otto I said hi", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        assertEquals("the judge was asked, as for any line that calls no bot", listOf("tell Otto I said hi"),
            (call.judge as FallbackJudge).let { (it.chain as LineJudge).asked })
        assertEquals(emptyList<String>(), call.sent())
    }

    @Test
    fun `with Admission Fast and NameOnly, the first line is taken back once the judge is known to be off, and Otto's name claims it`() {
        val call = call(chain = null, judgeMs = 150,
            settings = CallSettings(handsFree = true, admission = Admission.Fast, withoutJudge = WithoutJudge.NameOnly))
        call.burooj.says("book a table for two", fromMs = 1_000, toMs = 2_500)
        // "Who was that for?" plays from about 3.2 s; the claim comes after it.
        call.burooj.says("that was for Otto", fromMs = 7_000, toMs = 8_000)

        call.run(untilMs = 30_000)

        assertEquals("Fast sends the first line at once", endsAt, call.sentAt("book a table for two"))
        assertTrue("taken back once the verdict says the judge is off",
            call.actions.any { (it.value as? CallAction.TakeBackTurn)?.line?.text == "book a table for two" })
        assertEquals(1, call.whoFor())
        assertEquals("sent at once, then again when Otto's name claims it; the name itself is no turn",
            listOf("book a table for two", "book a table for two"), call.sent())
    }

    @Test
    fun `"Otto, yes" is not a bare name, so it never sends a held aside`() {
        val call = call(chain = null, judgeMs = 150, settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly))
        call.burooj.says("delete the old ones", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Otto, yes", fromMs = 7_000, toMs = 8_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("Otto, yes"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
    }

    companion object {
        const val JUDGE_MS = 2_500L
    }
}
