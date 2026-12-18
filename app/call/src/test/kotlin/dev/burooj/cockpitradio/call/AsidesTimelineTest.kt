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

    /** A chain that answers [line] only, and can't be reached for any other. */
    private fun upOnlyFor(line: String) = Judge { q ->
        val asked = q as JudgeQuestion.Addressed
        if (asked.transcript != line) throw IllegalStateException("unreachable")
        AddressingRules.addressed(asked.transcript, asked.currentBotId, asked.bots)
    }

    private fun call(
        chain: Judge? = LineJudge(),
        judgeMs: Long = JUDGE_MS,
        settings: CallSettings = CallSettings(handsFree = true, gateQuietMs = 30_000),
        startedLocked: Boolean = true,
    ) = CallTimeline(CallEngine("call-1")).apply {
        judge = FallbackJudge(chain)
        judgeLatencyMs = judgeMs
        burooj.handsFree = true
        burooj.checksVoice = true
        backend.tools["delete"] = "delete_files"
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true, startedLocked = startedLocked) }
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
        val call = call(judgeMs = 200)
        call.judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == "delete the old ones") 6_000L else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.backend.answers("otto", "Deleted.", afterMs = 1_000)
        // The judge answers a first line, so the call knows it is on (#48 round 1); then it is too slow.
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_500)
        call.burooj.says("hey Otto, delete the old ones", fromMs = 20_000, toMs = 21_500)

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's on today", "hey Otto, delete the old ones"), call.sent())
        assertEquals(1, call.backend.toolCalls.size)
        assertEquals("said once", 1, call.whoFor())
        assertTrue(call.transcript.none { it.text == "delete the old ones" })
    }

    @Test
    fun `a judge that can't be reached never admits a line that names no bot, nor one that only mentions Otto`() {
        val call = call(chain = upOnlyFor("what's on today"), judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.backend.answers("otto", "Sure.", afterMs = 1_000)
        // The judge answers a first line, so the call knows it is on (#48 round 1); then it can't be reached.
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_500)
        // Each after "Who was that for?" has played: speech over anything playing is ignored until barge-in (T-217).
        call.burooj.says("tell Otto I said hi", fromMs = 13_000, toMs = 14_000)
        call.burooj.says("Otto, what's next", fromMs = 19_000, toMs = 20_000)

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's on today", "Otto, what's next"), call.sent())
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
        call.backend.answers("otto", "Sunny.", afterMs = 1_000)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500) // answered: the judge is on (#48 round 1)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_500) // held: the first outage
        call.burooj.says("Otto, what's on today", fromMs = 14_000, toMs = 15_000) // a named line: the held one is let go
        call.burooj.says("delete the rest", fromMs = 20_000, toMs = 21_000) // held: a second outage

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's the weather", "Otto, what's on today"), call.sent())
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
        call.backend.answers("otto", "Sunny.", afterMs = 1_000)
        // The judge answers a first line, so the call knows it is on (#48 round 1).
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 9_000, toMs = 10_500)
        call.at(12_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 20_000)

        assertEquals(listOf("what's the weather"), call.sent())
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
        call.judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == aside) 3_500L else null }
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

    // #48 round 3 (Opus C, Sonnet 2): since #42 a "yes" over the reading is barge-in, so this no longer reaches the slow
    // judge; it is kept under what it shows. The slow-judge path is the round 3 variant below.
    @Test
    fun `a yes said over an approval's reading is barge-in, never an answer or a turn`() {
        val call = call()
        call.judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == "yes") 6_000L else null }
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
    fun `with Admission Fast and NameOnly, a line already sent is taken back once the judge is known to be off, and no claim sends it again`() {
        val call = call(chain = null, judgeMs = 150,
            settings = CallSettings(handsFree = true, admission = Admission.Fast, withoutJudge = WithoutJudge.NameOnly))
        call.burooj.says("book a table for two", fromMs = 1_000, toMs = 2_500)
        // From here the call knows the judge is off: NameOnly holds the next unnamed line, and asks once.
        call.burooj.says("and order the flowers", fromMs = 5_000, toMs = 6_000)
        call.burooj.says("that was for Otto", fromMs = 10_000, toMs = 11_000)

        call.run(untilMs = 30_000)

        assertEquals("Fast sends the first line at once", endsAt, call.sentAt("book a table for two"))
        assertTrue("taken back once the verdict says the judge is off",
            call.actions.any { (it.value as? CallAction.TakeBackTurn)?.line?.text == "book a table for two" })
        assertEquals("asked for the held line only", 1, call.whoFor())
        assertEquals("#48 round 1 (Opus N3): a line that reached Otto, whose tool may have run, is never sent again",
            listOf("book a table for two", "and order the flowers"), call.sent())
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

    // #48 round 1 -------------------------------------------------------------------------------------------------

    /** A chain that answers until a line has [word] in it: for that line it is down. So the call knows the judge is
     *  on (it answered a line), and then the judge fails mid-call. */
    private fun downFor(word: String) = Judge { q ->
        val line = q as JudgeQuestion.Addressed
        if (word in line.transcript) throw IllegalStateException("unreachable")
        AddressingRules.addressed(line.transcript, line.currentBotId, line.bots)
    }

    private val nameOnly = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)

    // The phone's recognizer writes no punctuation (#48 round 2, Opus 2): these are the words as it gives them.
    @Test
    fun `B1 - a question or a bare mention after a hold never claims it, and runs no tool`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly)
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500) // held; "Who was that for?" from about 3.2 s
        call.burooj.says("is it rose", fromMs = 6_000, toMs = 6_800)
        call.burooj.says("its rose", fromMs = 8_000, toMs = 8_600)
        call.burooj.says("was that otto", fromMs = 10_000, toMs = 10_800)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<String>(), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertTrue("the call never moved", call.actions.none { it.value is CallAction.SwitchBot })
    }

    @Test
    fun `B1 - "thats for rose" claims a held line, and "is that for rose" doesn't`() {
        fun claimed(words: String) = call(chain = null, judgeMs = 150, settings = nameOnly).run {
            burooj.says("what's for dinner", fromMs = 1_000, toMs = 2_500)
            burooj.says(words, fromMs = 6_000, toMs = 6_800)
            run(untilMs = 30_000)
            backend.received.map { it.botId to it.text }
        }
        assertEquals(listOf("rose" to "what's for dinner"), claimed("thats for rose"))
        assertEquals(emptyList<Pair<String, String>>(), claimed("is that for rose"))
    }

    @Test
    fun `a later hold cannot extend an earlier deadline or become claimable alone`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly)
        call.burooj.says("book a table for two", fromMs = 1_000, toMs = 2_500) // held at about 3.2 s
        call.burooj.says("and order the flowers", fromMs = 10_500, toMs = 11_800) // held at about 12.5 s
        call.burooj.says("that was for Otto", fromMs = 17_500, toMs = 18_500) // in at 19.05 s

        call.run(untilMs = 40_000)

        assertTrue("expiry cannot select a fragment", call.sent().isEmpty())
        assertTrue(call.actions.any { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
    }

    @Test
    fun `four separate turns require the complete request again`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly)
        call.burooj.says("book a table", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("for two", fromMs = 3_500, toMs = 4_300)
        call.burooj.says("at eight", fromMs = 5_500, toMs = 6_300)
        call.burooj.says("tomorrow", fromMs = 7_500, toMs = 8_300)
        call.burooj.says("otto", fromMs = 9_500, toMs = 10_000)

        call.run(untilMs = 40_000)

        assertTrue("neither the group nor a fragment goes", call.sent().isEmpty())
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        assertEquals("asked once", 1, call.whoFor())
    }

    /** A chain that is on and fails every time: the plugin answers judge_failed (every provider failed). */
    private val chainFailed = Judge { throw JudgeChainFailed() }

    // #48 round 2, Opus 1 (Sonnet N1): judge_failed proves the judge is on.
    @Test
    fun `round 2 - a chain that answers judge_failed from the first line holds every unnamed line, and no tool runs`() {
        val call = call(chain = chainFailed, judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("yeah just delete all of them", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the photos too", fromMs = 20_000, toMs = 21_500)
        call.burooj.says("and delete the backups", fromMs = 40_000, toMs = 41_500)
        call.burooj.says("Otto, what's on today", fromMs = 55_000, toMs = 56_500)

        call.run(untilMs = 60_000)

        assertEquals("only the line that calls Otto by name", listOf("Otto, what's on today"), call.sent())
        assertEquals("no tool ran", emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        // The first hold closed the gate, so the later asides never left the phone either, and Radio asked only once.
        assertEquals(1, call.whoFor())
    }

    @Test
    fun `round 2 - once judge_failed has said the judge is on, an unreachable plugin holds the line too`() {
        val call = call(chain = Judge { q ->
            if ("weather" in (q as JudgeQuestion.Addressed).transcript) throw JudgeChainFailed()
            throw IllegalStateException("unreachable")
        }, judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500) // judge_failed: held, and the judge is on
        call.burooj.says("Otto, what's on today", fromMs = 8_000, toMs = 9_500) // opens the gate, lets the held line go
        call.burooj.says("delete the old ones", fromMs = 20_000, toMs = 21_500) // unreachable: held, as the judge is on

        call.run(untilMs = 40_000)

        assertEquals(listOf("Otto, what's on today"), call.sent())
        assertEquals("no tool ran", emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        assertEquals("asked for each run", 2, call.whoFor())
    }

    @Test
    fun `round 2 - a judge too slow on the call's first line still lets it go, as an unreachable one does`() {
        val call = call(chain = LineJudge(), judgeMs = 6_000)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(listOf("what's the weather"), call.sent())
        assertEquals(0, call.whoFor())
    }

    // #48 round 2, Sonnet N3.
    @Test
    fun `a name queued behind a second failed verdict cannot release both lines`() {
        val call = call(chain = downFor("delete"), judgeMs = 200)
        call.judgeLatencyFor = { q -> if ("backups" in (q as? JudgeQuestion.Addressed)?.transcript.orEmpty()) 3_000L else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500) // the judge answers: it is on
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_000) // the judge is down: held, Radio asks
        call.burooj.says("and delete the backups", fromMs = 10_000, toMs = 11_000) // its verdict fails 3 s later
        call.burooj.says("Otto", fromMs = 12_000, toMs = 12_500) // said while that verdict is pending

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's on today"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        assertEquals("never asked again after the name", 1, call.whoFor())
    }

    @Test
    fun `item 1 - before the call knows whether the judge is on, a failed verdict lets the line go as today`() {
        val call = call(chain = unreachable, judgeMs = 200)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 20_000)

        assertEquals(listOf("what's the weather"), call.sent())
        assertEquals("nothing held, so Radio asks nothing", 0, call.whoFor())
    }

    @Test
    fun `item 1 - a call that ends before the judge's first answer still sends its first line`() {
        val call = call(chain = null, judgeMs = 6_000) // the judge is off, and its no_judge is slow
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
        call.at(4_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 20_000)

        assertEquals(listOf("what's the weather"), call.sent())
    }

    @Test
    fun `item 2 - a bare name said while an unnamed line waits for its verdict settles that line for the named bot`() {
        val call = call(chain = downFor("delete"), judgeMs = 200)
        call.judgeLatencyFor = { q -> if ("delete" in (q as? JudgeQuestion.Addressed)?.transcript.orEmpty()) 3_000L else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500) // the judge answers: it is on
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_000) // its verdict fails at about 11.55 s
        call.burooj.says("Otto", fromMs = 9_500, toMs = 10_000) // said while that verdict is pending

        call.run(untilMs = 40_000)

        assertEquals("the waiting line went to Otto once; the name itself is no turn",
            listOf("what's on today", "delete the old ones"), call.sent())
        assertEquals("settled by the name, so Radio never asks", 0, call.whoFor())
    }

    @Test
    fun `item 4 - live mode under Isolated - a judge that fails holds the line, and a name sends it to the live voice`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(downFor("delete"))
            judgeLatencyMs = 200
            burooj.handsFree = true
            burooj.checksVoice = true
            at(0) {
                CallEvent.CallStarted(it, otto, CallMode.Live, CallSettings(handsFree = true, gateQuietMs = 30_000),
                    roster = roster, ownVoice = true)
            }
            ticks(untilMs = 60_000)
        }
        call.liveVoice.answers("Two meetings.")
        call.liveVoice.answers("Done.")
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500) // the judge answers: it is on
        call.burooj.says("delete the old ones", fromMs = 8_000, toMs = 9_000) // the judge is down: held
        call.burooj.says("Otto", fromMs = 13_000, toMs = 13_500)

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's on today", "delete the old ones"), call.liveVoice.received.map { it.second })
        assertEquals("asked once, for the held line", 1, call.whoFor())
        assertTrue("no bot run", call.backend.received.isEmpty())
    }

    // #48 round 3 -------------------------------------------------------------------------------------------------

    /** A chain that is up for "what's on today" only, so the call knows the judge is on, and down for every other line. */
    private val upForTheFirst = upOnlyFor("what's on today")

    // Item 1 (Codex P1): a room question that mentions Otto, said while a line is held, is no claim.
    @Test
    fun `round 3 - a question about Otto said while a line is held never claims it, and no tool runs`() {
        for (question in listOf("was otto talking to you", "did otto do it", "ask otto later")) {
            val call = call(chain = upForTheFirst, judgeMs = 200)
            call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
            call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
            call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_000) // held: Radio asks
            call.burooj.says(question, fromMs = 10_000, toMs = 11_000)

            call.run(untilMs = 40_000)

            assertEquals(question, listOf("what's on today"), call.sent())
            assertEquals(question, emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        }
    }

    @Test
    fun `round 3 - "otto go ahead" claims the held line`() {
        val call = call(chain = upForTheFirst, judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("book a table for two", fromMs = 7_000, toMs = 8_000) // held: Radio asks
        call.burooj.says("otto go ahead", fromMs = 10_000, toMs = 10_800)

        call.run(untilMs = 40_000)

        assertEquals(listOf("what's on today", "book a table for two"), call.sent())
    }

    // Item 2 (Sonnet 1): the words left after a stop never claim.
    @Test
    fun `round 3 - "stop otto" over a reply cuts it, and never sends a held aside to Otto`() {
        val call = call(chain = upForTheFirst, judgeMs = 200)
        call.backend.answers("otto", "Two meetings today, the first at ten and the second at four in the afternoon.", afterMs = 5_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        // Said while Otto works: no name, the judge is down, so it is held and Radio asks who it was for.
        call.burooj.says("delete the old ones", fromMs = 4_000, toMs = 5_000)
        // Otto's reply plays from about 8 s; Burooj stops it, naming him.
        call.burooj.says("stop otto", fromMs = 10_000, toMs = 10_600)

        call.run(untilMs = 40_000)

        assertTrue("the reply was cut", call.actions.any { it.value is CallAction.StopPlayback })
        assertTrue("the held aside never reached Otto", call.sent().none { "delete" in it })
        assertEquals("no tool ran", emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
    }

    // Item 3 (Opus B, probe P5): a name queued behind a pending verdict claims by the time it was said.
    @Test
    fun `a name said in time cannot release two turns even after the first deadline passes`() {
        val call = call(chain = upForTheFirst, judgeMs = 200)
        call.judgeLatencyFor = { q -> if ("backups" in (q as? JudgeQuestion.Addressed)?.transcript.orEmpty()) 3_500L else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_200) // in at 8.75 s, held at about 8.95 s
        call.burooj.says("and the backups", fromMs = 15_000, toMs = 16_000) // its verdict fails at about 20.05 s
        call.burooj.says("otto", fromMs = 17_500, toMs = 17_900) // in at 18.45 s: inside the first line's 10 s

        call.run(untilMs = 40_000)

        assertEquals("neither turn nor the name is sent", listOf("what's on today"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertEquals(1, call.actions.count { it.value == CallAction.PlayCue(Cue.RepeatRequest) })
        assertEquals("asked once", 1, call.whoFor())
    }

    // A thinking pause within one turn must preserve the original word order.
    @Test
    fun `a claim sends an unfinished thought and its continuation as one turn in order`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("and call it pasta", fromMs = 4_000, toMs = 5_000)
        call.burooj.says("otto", fromMs = 7_000, toMs = 7_400)

        call.run(untilMs = 30_000)

        assertEquals("one turn, so the backend can't reorder it",
            listOf("set a timer for ten minutes and call it pasta"),
            call.actions.mapNotNull { (it.value as? CallAction.SendVoiceTurn)?.text })
        assertTrue("one line on the call screen", call.transcript.any { it.text == "set a timer for ten minutes and call it pasta" })
    }

    // Item 5 (Codex P1, CallEngine): a named request queued behind the held line's verdict lets the held line go.
    @Test
    fun `round 3 - a named request said while the aside's verdict is pending lets the aside go, so a later name sends nothing old`() {
        val call = call(chain = upForTheFirst, judgeMs = 200)
        call.judgeLatencyFor = { q -> if ("delete" in (q as? JudgeQuestion.Addressed)?.transcript.orEmpty()) 3_000L else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.backend.answers("otto", "Sunny.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_000) // its verdict fails at about 11.55 s
        call.burooj.says("Otto, what's the weather", fromMs = 9_000, toMs = 10_500) // queued behind it
        call.burooj.says("otto", fromMs = 15_000, toMs = 15_400)

        call.run(untilMs = 40_000)

        assertTrue("the aside never reached Otto", call.sent().none { "delete" in it })
        assertEquals(emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
    }

    // Item 6 (Codex P2): with the judge known off and NameOnly, ending the call sends no unnamed line.
    @Test
    fun `round 3 - with the judge known off and NameOnly, an unnamed line pending at the end of the call is never sent`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly)
        call.judgeLatencyFor = { q -> if ("flowers" in (q as? JudgeQuestion.Addressed)?.transcript.orEmpty()) 3_000L else null }
        call.burooj.says("book a table for two", fromMs = 1_000, toMs = 2_500) // no_judge: the judge is off; held
        call.burooj.says("otto", fromMs = 5_000, toMs = 5_400) // claims it, and opens the gate
        call.burooj.says("and order the flowers", fromMs = 8_000, toMs = 9_000) // its no_judge is slow
        call.at(10_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 20_000)

        assertEquals(listOf("book a table for two"), call.sent())
    }

    @Test
    fun `NameWhileBusy keeps the known judge-off policy at End even while an aside waits`() {
        val call = call(chain = null, judgeMs = 150, settings = nameOnly.copy(withoutJudge = WithoutJudge.NameWhileBusy))
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) 3_000 else null }
        call.backend.answers("otto", "Two meetings.", afterMs = 20_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 5_000, toMs = 6_000)
        call.at(7_000) { CallEvent.EndRequested(it) }
        call.run(untilMs = 10_000)

        assertEquals(listOf("what's on today"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
    }

    // Item 7 (Sonnet 3/4): a line the judge places for a bot lets the held lines go, as a named line does.
    @Test
    fun `round 3 - a line the judge places for Rose lets the held aside go, so a later name sends nothing old`() {
        val call = call(chain = Judge { q ->
            val line = q as JudgeQuestion.Addressed
            when {
                "delete" in line.transcript -> throw IllegalStateException("unreachable")
                "dinner" in line.transcript -> JudgeAnswer.Addressed("rose")
                else -> AddressingRules.addressed(line.transcript, line.currentBotId, line.bots)
            }
        }, judgeMs = 200)
        call.backend.answers("otto", "Two meetings.", afterMs = 1_000)
        call.backend.answers("rose", "Pasta.", afterMs = 1_000)
        call.burooj.says("what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("delete the old ones", fromMs = 7_000, toMs = 8_000) // held
        call.burooj.says("is dinner ready", fromMs = 9_000, toMs = 10_000) // the judge: for Rose
        call.burooj.says("otto", fromMs = 14_000, toMs = 14_400)

        call.run(untilMs = 40_000)

        assertTrue("Rose got her line", call.backend.received.any { it.botId == "rose" && it.text == "is dinner ready" })
        assertTrue("the aside never reached a bot", call.sent().none { "delete" in it })
        assertEquals(emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
    }

    // Item 8 (Opus C, Sonnet 2): a "yes" after the reading, with the gate closed and the judge too slow.
    @Test
    fun `round 3 - a stale yes to the room after the reading never reaches Otto, even when the judge is too slow`() {
        staleYesAfterReading(startedLocked = true)
        staleYesAfterReading(startedLocked = false)
    }

    private fun staleYesAfterReading(startedLocked: Boolean) {
        val judge = LineJudge(room = setOf("honey can you grab the door"))
        val call = call(chain = judge, startedLocked = startedLocked)
        call.judgeLatencyFor = { q -> if ((q as? JudgeQuestion.Addressed)?.transcript == "yes") 6_000L else null }
        call.backend.answers("otto", "Done.", afterMs = 30_000)
        call.burooj.says("Otto, clear out my downloads", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("honey can you grab the door", fromMs = 4_000, toMs = 5_000) // the judge: for the room
        call.at(9_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "clear 40 files")) }
        // The read-out plays out by about 12 s; the "yes" comes after it, to the room.
        call.burooj.says("yes", fromMs = 15_000, toMs = 15_400)

        call.run(untilMs = 40_000)

        if (!startedLocked) assertTrue(call.speaker.spoken.any { it.text.endsWith("Yes or no?") })
        assertTrue("the slow judge was asked about the yes", "yes" in judge.asked)
        assertEquals(listOf("Otto, clear out my downloads"), call.sent())
        assertTrue(call.actions.none { it.value is CallAction.AnswerApproval })
    }

    @Test
    fun `a late no_judge after timeout cannot turn off isolation for later lines`() {
        val call = call(chain = Judge { q ->
            val line = q as JudgeQuestion.Addressed
            when (line.transcript) {
                "older" -> throw JudgeOff()
                aside -> toTheRoom
                else -> AddressingRules.addressed(line.transcript, line.currentBotId, line.bots)
            }
        }, judgeMs = 150)
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == "older") 6_000 else null }
        call.backend.answers("otto", "Sunny.", afterMs = 500)
        call.backend.answers("otto", "Rain.", afterMs = 500)
        call.burooj.says("weather today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("older", fromMs = 6_000, toMs = 7_000)
        call.burooj.says("Otto, and tomorrow", fromMs = 11_900, toMs = 12_500)
        call.burooj.says(aside, fromMs = 17_000, toMs = 18_000)
        call.run(untilMs = 30_000)

        assertEquals(listOf("weather today", "Otto, and tomorrow"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
    }

    companion object {
        const val JUDGE_MS = 2_500L
    }
}
