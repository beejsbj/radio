package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-312 (T-309 stories 21 to 24): Burooj turns to someone in the room and back, and the aside never starts work,
 * answers anything or becomes memory. Timelines (seam 1), synthetic speech only.
 *
 * A hands-free call with Burooj's voice enrolled. The backend's fake tool runs [TOOL_MS] after a turn containing "drafts"
 * arrives, as an agent would act on it, long before any judge's answer. With the guard ([Admission.Isolated], and with
 * the chain off [WithoutJudge.NameOnly], the strict setting Burooj opts into) a
 * line reaches Otto only with authority: it calls him by name, or the judge's chain said it was for a bot. Each case
 * that matters has a twin with the guard off, which must show the failure.
 */
class AsideTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val roster = listOf(otto, rose)

    private val aside = "delete the old drafts"
    private val toTheRoom = JudgeAnswer.Addressed(null, toABot = false)

    /** The judge's chain, on: scripted lines get their answer; any other line is for a bot, the one it calls by name if
     *  any. A real verdict, not the phone's rules. */
    private class Chain(private val answers: Map<String, JudgeAnswer.Addressed> = emptyMap()) : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            return answers[q.transcript] ?: AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    /** A chain that answers [up] only: down for every other question. */
    private class DownBut(private val up: String) : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
            val q = question as JudgeQuestion.Addressed
            if (q.transcript != up) throw IllegalStateException("unreachable")
            return AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
        }
    }

    /** A chain that is down: every question fails, so the phone's rules answer. */
    private class Down : Judge {
        override suspend fun answer(question: JudgeQuestion): JudgeAnswer = throw IllegalStateException("unreachable")
    }

    /** [chain] null: the chain is off (the default), and the phone's rules answer at once. */
    private fun call(chain: Judge? = null, guard: Boolean = true, judgeMs: Long = if (chain == null) 0 else 2_500) =
        CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain)
            judgeLatencyMs = judgeMs
            burooj.handsFree = true
            burooj.checksVoice = true
            backend.tools["drafts"] = "delete_files"
            // [guard]: the isolated default with the judge on, and the strict opt-in (WithoutJudge.NameOnly) with it off.
            // Off: T-298's path (Admission.Fast), and today's behaviour with the judge off (WithoutJudge.Open).
            val settings = CallSettings(handsFree = true, gateQuietMs = 60_000,
                admission = if (guard) Admission.Isolated else Admission.Fast,
                withoutJudge = if (guard) WithoutJudge.NameOnly else WithoutJudge.Open)
            // Unlocked, so a card can be answered by voice (T-218).
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = true, startedLocked = false) }
            ticks(untilMs = 90_000)
        }

    private fun CallTimeline.sent(): List<Pair<String, String>> = backend.received.map { it.botId to it.text }
    private fun CallTimeline.cueNames(): List<Cue> = actions.mapNotNull { (it.value as? CallAction.PlayCue)?.cue }
    private fun CallTimeline.tookBack(): List<CallAction> = actions.map { it.value }.filter { it is CallAction.TakeBackTurn || it is CallAction.StopBotTurn }

    /** Everything the call did with [text], but for asking the judge: a turn, a transcript line, speech, a mark. */
    private fun CallTimeline.kept(text: String): List<CallAction> =
        actions.map { it.value }.filter { it !is CallAction.AskJudge && it.toString().contains(text, ignoreCase = true) }

    // A line said from 1.0 s to 2.5 s ends at 3.05 s (the pause, then the transcript).

    @Test
    fun `an actionable aside never reaches Otto, and Radio asks who it was for`() {
        val call = call()
        call.backend.answers("otto", "Sales are up.", afterMs = 2_000)
        call.burooj.says("Otto, summarise those reports", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 60_000)

        assertEquals("only the request to Otto leaves the phone", listOf("otto" to "Otto, summarise those reports"), call.sent())
        assertEquals("the fake tool never runs", emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        assertEquals("no trace of it: no turn, no transcript line, no speech, no mark", emptyList<CallAction>(), call.kept(aside))
        assertEquals("asked once", 1, call.cueNames().count { it == Cue.WhoFor })
        assertEquals("the gate is closed", CallStatus(gateClosed = true), call.engine.status)
    }

    @Test
    fun `with the guard off, the same aside reaches Otto and runs the tool`() {
        val call = call(guard = false)
        call.backend.answers("otto", "Sales are up.", afterMs = 2_000)
        call.burooj.says("Otto, summarise those reports", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 60_000)

        assertTrue("the failure T-312 fixes: the aside is a turn", "otto" to aside in call.sent())
        assertEquals(listOf(Triple(13_550L + TOOL_MS, "delete_files", aside)), call.backend.toolCalls)
    }

    @Test
    fun `a delayed "for the room" from the chain finds nothing to take back`() {
        val call = call(Chain(mapOf(aside to toTheRoom)))
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        assertEquals(emptyList<Pair<String, String>>(), call.sent())
        assertEquals(emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
        assertEquals("nothing went, so nothing is taken back or stopped", emptyList<CallAction>(), call.tookBack())
        assertEquals(CallStatus(gateClosed = true), call.engine.status)
    }

    @Test
    fun `with the guard off, the fake tool runs before the chain's "for the room" can take the line back`() {
        val call = call(Chain(mapOf(aside to toTheRoom)), guard = false)
        call.backend.answers("otto", "Deleting them.", afterMs = 4_000)
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        val ran = call.backend.toolCalls.single().first
        val takenBack = call.actions.first { it.value is CallAction.TakeBackTurn }.at
        assertEquals(3_050L + TOOL_MS, ran)
        assertEquals(3_050L + 2_500, takenBack)
        assertTrue("the tool ran ${takenBack - ran} ms before the take-back", ran < takenBack)
    }

    @Test
    fun `work under way is neither displaced nor interrupted by an aside`() {
        val call = call(Chain(mapOf(aside to toTheRoom)))
        call.backend.tools["reports"] = "read_reports"
        call.backend.answers("otto", "Three reports: sales up, costs flat.", afterMs = 8_000)
        call.burooj.says("Otto, summarise those reports", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 4_000, toMs = 5_000)

        call.run(untilMs = 30_000)

        assertEquals(listOf("otto" to "Otto, summarise those reports"), call.sent())
        assertEquals(listOf("read_reports"), call.backend.toolCalls.map { it.second })
        assertEquals("no take-back, no stop", emptyList<CallAction>(), call.tookBack())
        assertEquals(listOf("Three reports: sales up, costs flat."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `the same words said to Otto act once, at once, without asking the judge`() {
        for (chain in listOf<Judge?>(null, Chain())) {
            val call = call(chain)
            call.backend.answers("otto", "Deleted.", afterMs = 1_200)
            call.burooj.says("Otto, $aside", fromMs = 1_000, toMs = 2_500)

            call.run(untilMs = 30_000)

            assertEquals("sent as the turn ends (chain ${if (chain == null) "off" else "on"})", listOf(3_050L), call.backend.received.map { it.at })
            assertEquals("the tool runs once", 1, call.backend.toolCalls.size)
            assertTrue("a clear address needs no judge", call.actions.none { it.value is CallAction.AskJudge })
            assertTrue(Cue.WhoFor !in call.cueNames())
        }
    }

    @Test
    fun `the phone's rules, a slow chain or a chain that is down never grant authority`() {
        val off = call()
        off.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
        off.run(untilMs = 40_000)
        assertEquals("chain off: never sent", emptyList<Pair<String, String>>(), off.sent())
        assertEquals("chain off: Radio asks", listOf(Cue.WhoFor), off.cueNames())
        assertEquals("chain off: no trace", emptyList<CallAction>(), off.kept(aside))

        // A slow or down chain holds a line once the call knows the chain is on: it answered a first line (#48 round
        // 1). Before that, a failure lets the line go as with the chain off (AsidesTimelineTest, item 1).
        val warm = "what's the weather"
        val slow = call(Chain(), judgeMs = 300).apply {
            judgeLatencyFor = { q -> if ((q as JudgeQuestion.Addressed).transcript == aside) 6_000L else null }
        }
        val down = call(DownBut(warm), judgeMs = 300)
        for ((name, call) in listOf("chain slow" to slow, "chain down" to down)) {
            call.backend.answers("otto", "Sunny.", afterMs = 1_000)
            call.burooj.says(warm, fromMs = 1_000, toMs = 2_500)
            call.burooj.says(aside, fromMs = 7_000, toMs = 8_500)

            call.run(untilMs = 40_000)

            assertEquals("$name: never sent", listOf("otto" to warm), call.sent())
            assertEquals("$name: Radio asks", 1, call.cueNames().count { it == Cue.WhoFor })
            assertEquals("$name: no trace", emptyList<CallAction>(), call.kept(aside))
        }
    }

    @Test
    fun `strict admission never sends the first aside on failure, timeout or End before the first verdict`() {
        for (latency in listOf(150L, 6_000L, null)) {
            val call = call(Down(), judgeMs = latency ?: 3_000)
            call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
            if (latency == null) call.at(4_000) { CallEvent.EndRequested(it) }
            call.run(untilMs = 20_000)

            assertTrue("judge delay $latency, no run", call.sent().isEmpty())
            assertTrue(call.backend.toolCalls.isEmpty())
            assertTrue(call.kept(aside).isEmpty())
            if (latency != null) assertEquals(listOf(Cue.WhoFor), call.cueNames())
        }
    }

    @Test
    fun `a stop naming Otto cannot claim an aside still awaiting its verdict`() {
        val call = call()
        call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) 3_500 else 100 }
        call.backend.answers("otto", "You have two meetings today, one at ten and the other at four.", afterMs = 3_000)
        call.burooj.says("Otto, what's on today", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 4_000, toMs = 5_000)
        call.burooj.says("stop otto", fromMs = 7_000, toMs = 7_500)
        call.run(untilMs = 20_000)

        assertTrue("cut before the verdict", call.speaker.stoppedAt.single() < 9_050)
        assertEquals(listOf("otto" to "Otto, what's on today"), call.sent())
        assertTrue(call.backend.toolCalls.isEmpty())
        assertTrue(call.kept(aside).isEmpty())
    }

    @Test
    fun `a stop retires earlier asides whether or not the verdict has arrived`() {
        for (delay in listOf(100L, 3_500L)) {
            val call = call()
            call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) delay else 100 }
            call.backend.answers("otto", "You have two meetings today, one at ten and the other at four.", afterMs = 3_000)
            call.burooj.says("Otto, what's on today", fromMs = 1_000, toMs = 2_500)
            call.burooj.says(aside, fromMs = 4_000, toMs = 5_000)
            call.burooj.says("stop", fromMs = 7_000, toMs = 7_500)
            call.burooj.says("Otto", fromMs = 11_000, toMs = 11_500)
            call.run(untilMs = 20_000)

            assertTrue(call.speaker.stoppedAt.single() < 9_050)
            assertTrue("judge delay $delay", call.kept(aside).isEmpty())
            assertTrue(call.backend.toolCalls.isEmpty())
        }
    }

    @Test
    fun `a yes cannot overtake an aside or wait for a later name as a new turn`() {
        for (delay in listOf(100L, 3_900L)) {
            val call = call()
            call.judgeLatencyFor = { if ((it as? JudgeQuestion.Addressed)?.transcript == aside) delay else 100 }
            call.backend.answers("otto", "Done.", afterMs = 30_000)
            call.burooj.says("Otto, check the calendar", fromMs = 1_000, toMs = 2_500)
            call.burooj.says(aside, fromMs = 9_000, toMs = 10_000)
            // After the aside was asked about at 10.55 s. The reading finishes by 13 s.
            call.at(10_600) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "copy")) }
            call.burooj.says("yes", fromMs = 13_100, toMs = 13_500)
            // After the aside expires, but inside the yes's own window if Radio wrongly held it.
            call.burooj.says("Otto", fromMs = 20_900 + delay, toMs = 21_300 + delay)
            call.run(untilMs = 28_000)

            assertTrue(call.speaker.spoken.any { it.text.endsWith("Yes or no?") })
            assertTrue("judge delay $delay", call.backend.cardAnswers.isEmpty())
            assertTrue("a stale answer cannot become a turn", call.sent().none { "yes" in it.second })
            assertTrue(call.backend.toolCalls.isEmpty())
            assertTrue(call.kept(aside).isEmpty())
        }
    }

    @Test
    fun `naming Otto after "who was that for" sends the held lines to him, once, in order`() {
        val call = call()
        call.backend.answers("otto", "Ten minutes, named pasta.", afterMs = 1_200)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("and call it pasta", fromMs = 3_200, toMs = 4_000)
        // Held at 3.05 s and 4.55 s; "who was that for?" once. "That was for Otto" ends at 7.55 s.
        call.burooj.says("that was for Otto", fromMs = 6_000, toMs = 7_000)

        call.run(untilMs = 30_000)

        // One turn, joined in order, since #48 round 3 (Codex P2): two sends could reach the backend in either order.
        assertEquals(listOf("otto" to "set a timer for ten minutes and call it pasta"), call.sent())
        assertEquals("when he names Otto", listOf(7_550L), call.backend.received.map { it.at })
        assertEquals("the name itself is not a turn", 1, call.backend.received.size)
        assertEquals(1, call.cueNames().count { it == Cue.WhoFor })
        assertEquals(CallStatus(talking = true), call.engine.status)
    }

    @Test
    fun `naming Rose claims the held line for her, and the call moves`() {
        val call = call()
        call.backend.answers("rose", "Lentil soup.", afterMs = 1_200)
        call.burooj.says("what's for dinner", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Rose", fromMs = 5_000, toMs = 5_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("rose" to "what's for dinner"), call.sent())
        assertEquals(listOf(rose), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
    }

    @Test
    fun `a held line no name claims in time is let go`() {
        val call = call()
        call.backend.answers("otto", "Yes?", afterMs = 1_200)
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
        // Held at 3.05 s; its time runs out at 13.05 s; "Otto" ends at 15.55 s.
        call.burooj.says("Otto", fromMs = 14_500, toMs = 15_000)

        call.run(untilMs = 40_000)

        assertEquals("the name alone goes, as any line calling him does", listOf("otto" to "Otto"), call.sent())
        assertEquals(emptyList<CallAction>(), call.kept(aside))
    }

    @Test
    fun `the earlier topic and its work survive the aside, in order`() {
        val call = call()
        call.backend.answers("otto", "Ten minutes, starting now.", afterMs = 1_200)
        call.backend.answers("otto", "Fifteen it is.", afterMs = 1_200)
        call.burooj.says("Otto, set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 8_000, toMs = 9_000)
        call.burooj.says("Otto, make it fifteen", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 40_000)

        assertEquals(listOf("otto" to "Otto, set a timer for ten minutes", "otto" to "Otto, make it fifteen"), call.sent())
        assertEquals(
            listOf("Otto, set a timer for ten minutes", "Ten minutes, starting now.", "Otto, make it fifteen", "Fifteen it is."),
            call.transcript.map { it.text },
        )
        assertEquals(emptyList<Triple<Long, String, String>>(), call.backend.toolCalls)
    }

    @Test
    fun `a new request to Otto lets the held aside go, so a later "Otto" alone doesn't send it`() {
        val call = call()
        call.backend.answers("otto", "Fifteen it is.", afterMs = 1_200)
        call.backend.answers("otto", "Yes?", afterMs = 1_200)
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Otto, make it fifteen", fromMs = 4_000, toMs = 5_000)
        // Still inside the held line's 10 s (3.05 s to 13.05 s).
        call.burooj.says("Otto", fromMs = 9_000, toMs = 9_400)

        call.run(untilMs = 40_000)

        assertEquals(listOf("otto" to "Otto, make it fifteen", "otto" to "Otto"), call.sent())
        assertEquals(emptyList<CallAction>(), call.kept(aside))
    }

    @Test
    fun `End before the chain's verdict sends nothing that had no authority`() {
        for (guard in listOf(true, false)) {
            val call = call(Chain(), guard = guard)
            call.backend.answers("otto", "Sunny.", afterMs = 1_000)
            call.backend.answers("otto", "Sales are up.", afterMs = 8_000)
            // The chain answers a first line, so the call knows it is on (#48 round 1).
            call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
            call.burooj.says("Otto, summarise those reports", fromMs = 9_000, toMs = 10_500)
            // Said while Otto works, so it waits for the chain (2.5 s); End comes first.
            call.burooj.says(aside, fromMs = 12_000, toMs = 13_000)
            call.at(14_000) { CallEvent.EndRequested(it) }

            call.run(untilMs = 30_000)

            val asideSent = call.sent().any { it.second == aside }
            if (guard) assertTrue("the guard keeps it on the phone", !asideSent)
            else assertTrue("the failure: the phone's rules send it to Otto at the end", asideSent)
        }
    }

    @Test
    fun `a late verdict for an older line grants nothing, and the named line after it still goes`() {
        val call = call(Chain())
        // The chain answers a first line at 3.35 s, so the call knows it is on (#48 round 1). It would call the aside
        // "for a bot", but only at 15.05 s, after the 4 s limit (13.05 s).
        call.judgeLatencyFor = { q -> if ((q as JudgeQuestion.Addressed).transcript == aside) 6_000 else 300 }
        call.backend.answers("otto", "Sunny.", afterMs = 1_000)
        call.backend.answers("otto", "Clear skies.", afterMs = 1_200)
        call.burooj.says("what's the weather", fromMs = 1_000, toMs = 2_500)
        call.burooj.says(aside, fromMs = 7_000, toMs = 8_500)
        call.burooj.says("Otto, and tomorrow", fromMs = 10_000, toMs = 11_000)

        call.run(untilMs = 40_000)

        assertEquals("the named line waits behind the older one, then goes",
            listOf("otto" to "what's the weather", "otto" to "Otto, and tomorrow"), call.sent())
        assertEquals(13_350L, call.backend.received.last().at)
        assertEquals("the late verdict changes nothing", emptyList<CallAction>(), call.kept(aside))
    }

    @Test
    fun `with the guard off, the older line went at once and its tool ran`() {
        val call = call(Chain(), guard = false)
        call.judgeLatencyFor = { q -> if ((q as JudgeQuestion.Addressed).transcript == aside) 6_000 else 300 }
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 40_000)

        assertEquals(listOf(3_050L + TOOL_MS), call.backend.toolCalls.map { it.first })
    }

    @Test
    fun `an aside that mentions Rose doesn't move the call, and calling Rose leaves it behind`() {
        val call = call()
        call.backend.answers("rose", "Lentil soup.", afterMs = 1_200)
        call.backend.answers("otto", "Four minutes left.", afterMs = 1_200)
        call.burooj.says("tell Rose's sister I'm late", fromMs = 1_000, toMs = 2_500)
        call.burooj.says("Rose, what's for dinner", fromMs = 5_000, toMs = 6_000)
        call.burooj.says("Otto, how long on the timer", fromMs = 12_000, toMs = 13_000)

        call.run(untilMs = 40_000)

        assertEquals(listOf("rose" to "Rose, what's for dinner", "otto" to "Otto, how long on the timer"), call.sent())
        assertEquals(listOf(rose, otto), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
        assertEquals(emptyList<CallAction>(), call.kept("Rose's sister"))
    }

    @Test
    fun `a "yes" said to the room after turning away doesn't answer the approval Otto waits on`() {
        for (guard in listOf(true, false)) {
            val call = call(guard = guard)
            call.backend.answers("otto", "Clearing them.", afterMs = 20_000)
            call.burooj.says("Otto, clean up my downloads", fromMs = 1_000, toMs = 2_500)
            // Said while Otto works; the phone's rules hear no name in it, so the guard holds it and closes the gate.
            call.burooj.says("honey, can you grab the door", fromMs = 4_000, toMs = 5_000)
            call.at(6_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "clear 40 files")) }
            // The read-out, "Otto wants to clear 40 files. Yes or no?", plays out by about 8.9 s.
            call.burooj.says("yes", fromMs = 10_000, toMs = 10_400)

            call.run(untilMs = 40_000)

            assertTrue("the card was read out", call.speaker.spoken.any { it.text.endsWith("Yes or no?") })
            if (guard) {
                assertEquals("no answer: the gate was closed", emptyList<CallAction>(), call.backend.cardAnswers)
                assertTrue("and the yes is no turn either", call.sent().none { it.second == "yes" })
            } else {
                assertEquals("the failure: the room's yes approves", listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
            }
        }
    }

    @Test
    fun `with the gate open, a spoken yes still answers the approval`() {
        val call = call()
        call.backend.answers("otto", "Clearing them.", afterMs = 20_000)
        call.burooj.says("Otto, clean up my downloads", fromMs = 1_000, toMs = 2_500)
        call.at(6_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "clear 40 files")) }
        call.burooj.says("yes", fromMs = 10_000, toMs = 10_400)

        call.run(untilMs = 40_000)

        assertEquals(listOf(CallAction.AnswerApproval("otto", "a_1", approved = true)), call.backend.cardAnswers)
        assertTrue(Cue.WhoFor !in call.cueNames())
    }

    @Test
    fun `a mark while an aside still waits for the chain keeps it out of the excerpt`() {
        val call = call(Chain(mapOf(aside to toTheRoom)))
        // Waits for the chain until 5.55 s.
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
        // Marked at 4.75 s.
        call.burooj.says("Radio, that felt off", fromMs = 3_200, toMs = 4_200)

        call.run(untilMs = 30_000)

        val excerpt = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single().transcript.map { it.text }
        assertTrue("no aside in the excerpt: $excerpt", excerpt.none { aside in it })
    }

    @Test
    fun `once a held line's time runs out, a later unnamed line doesn't join it`() {
        val call = call()
        call.backend.answers("otto", "Yes?", afterMs = 1_200)
        // Held at 3.05 s, let go at 13.05 s.
        call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
        // The gate is closed and nothing is held: it stays on the phone.
        call.burooj.says("what's for dinner", fromMs = 20_000, toMs = 21_000)
        call.burooj.says("Otto", fromMs = 23_000, toMs = 23_400)

        call.run(untilMs = 40_000)

        assertEquals(listOf("otto" to "Otto"), call.sent())
    }

    @Test
    fun `a reconnect replays nothing held, and a claim after one sends the line once`() {
        val call = call()
        call.backend.answers("otto", "Ten minutes.", afterMs = 1_200)
        call.burooj.says("set a timer for ten minutes", fromMs = 1_000, toMs = 2_500)
        call.at(4_000) { CallEvent.Connectivity(it, online = false) }
        call.at(6_000) { CallEvent.Connectivity(it, online = true) }
        call.burooj.says("Otto", fromMs = 7_000, toMs = 7_500)
        call.burooj.says(aside, fromMs = 15_000, toMs = 16_000)
        call.at(18_000) { CallEvent.Connectivity(it, online = false) }
        call.at(40_000) { CallEvent.Connectivity(it, online = true) }

        call.run(untilMs = 60_000)

        assertEquals(listOf("otto" to "set a timer for ten minutes"), call.sent())
        assertEquals(emptyList<CallAction>(), call.kept(aside))
    }

    @Test
    fun `a mark keeps an aside out of its excerpt`() {
        for (guard in listOf(true, false)) {
            val call = call(guard = guard)
            call.backend.answers("otto", "Deleted.", afterMs = 1_200)
            call.burooj.says(aside, fromMs = 1_000, toMs = 2_500)
            call.burooj.says("Radio, that felt off", fromMs = 8_000, toMs = 9_200)

            call.run(untilMs = 30_000)

            val excerpt = call.actions.mapNotNull { (it.value as? CallAction.MarkFeltOff)?.mark }.single().transcript.map { it.text }
            if (guard) assertTrue("no aside in the feedback excerpt: $excerpt", excerpt.none { aside in it })
            else assertTrue("the failure: the aside is in the excerpt", excerpt.any { aside in it })
        }
    }

    @Test
    fun `another voice saying the same words never leaves the phone, even to the judge`() {
        val call = call(Chain())
        call.burooj.someoneElseSays(aside, fromMs = 1_000, toMs = 2_500)

        call.run(untilMs = 30_000)

        assertTrue(call.actions.none { it.value.toString().contains(aside) })
    }

    @Test
    fun `measured - what the guard costs an ordinary admitted turn`() {
        fun sentAt(text: String, chain: Judge?, guard: Boolean): Long? = call(chain, guard).run {
            backend.answers("otto", "Done.", afterMs = 1_200)
            burooj.says(text, fromMs = 1_000, toMs = 2_500)
            run(untilMs = 30_000)
            backend.received.firstOrNull()?.at?.minus(3_050)
        }
        val named = sentAt("Otto, what's the weather", null, true) to sentAt("Otto, what's the weather", null, false)
        val chainOn = sentAt("what's the weather", Chain(), true) to sentAt("what's the weather", Chain(), false)
        val chainOff = sentAt("what's the weather", null, true) to sentAt("what's the weather", null, false)
        println("T-312 measured, ms after the turn ends (guard on / off): named $named, unnamed chain on (2.5 s) $chainOn, unnamed chain off $chainOff")

        assertEquals("a line that names Otto costs nothing", 0L to 0L, named)
        assertEquals("an unnamed line waits for the chain's verdict", 2_500L to 0L, chainOn)
        assertEquals("with the chain off, an unnamed line goes only once he names Otto", null to 0L, chainOff)
    }
}
