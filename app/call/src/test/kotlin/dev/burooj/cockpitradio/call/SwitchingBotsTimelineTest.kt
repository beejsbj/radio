package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * T-215: switching bots by name mid-call, as timelines (seam 1).
 *
 * The judge here is the one a call really uses: [FallbackJudge], the plugin's chain when it answers
 * and the phone's rules ([AddressingRules]) when it can't. Out of the box the plugin's chain is off,
 * so the phone's rules decide; [chainOff] models that, [unreachable] a plugin the phone can't reach,
 * and a [ScriptedJudge] a chain that answers.
 */
class SwitchingBotsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val rose = CallBot("rose", "Rose", voice = "af_nicole")
    private val cook = CallBot("cook", "Cook", voice = "af_bella")
    private val roster = listOf(otto, rose, cook)

    /** The plugin answered 503 `no_judge`: its chain is off, the default. */
    private val chainOff = Judge { throw IllegalStateException("no_judge") }

    /** The plugin can't be reached. */
    private val unreachable = Judge { throw IOException("Can't reach the backend") }

    private fun call(judge: Judge, handsFree: Boolean = false) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        burooj.handsFree = handsFree
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, CallSettings(handsFree = handsFree), roster = roster) }
    }

    /** One push-to-talk turn: press at [from] - 100, say [text], release 200 ms after. */
    private fun CallTimeline.turn(text: String, from: Long, to: Long) {
        burooj.says(text, fromMs = from, toMs = to)
        at(from - 100) { CallEvent.TalkPressed(it) }
        at(to + 200) { CallEvent.TalkReleased(it) }
    }

    private fun overlappingRequests(next: CallBot) = call(chainOff).apply {
        turn("Otto, what's the forecast", from = 1_000, to = 2_000)
        turn("${next.name}, what time is it", from = 5_000, to = 6_000)
        ticks(untilMs = 190_000)
    }

    private fun CallTimeline.startFirstWithoutReply() {
        backend.ignores(otto.id)
        at(4_000) {
            val request = checkNotNull(transcript.single().directRequestId)
            CallEvent.Run(it, RunEvent.TurnStarted(otto.id, "forecast", request))
        }
    }

    private fun CallTimeline.checkTimeouts(next: CallBot, vararg rows: Int) {
        val requests = actions.mapNotNull { it.value as? CallAction.SendVoiceTurn }
        assertEquals(listOf(otto.id, next.id), backend.received.map { it.botId })
        assertEquals(listOf(otto, next), requests.map { it.bot })
        assertEquals(requests.map { it.clientTurnId }, transcript.mapNotNull { it.directRequestId })
        // These presses identify the request row without opting the caller's words into feedback.
        assertTrue(transcript.filter { it.speaker == Speaker.Burooj }.all { it.turnId == null })
        assertEquals(rows.map { CallAction.NoAnswer(requests[it].bot, requests[it].clientTurnId) },
            actions.mapNotNull { it.value as? CallAction.NoAnswer })
        assertEquals(rows.map { requests[it].clientTurnId },
            actions.mapNotNull { (it.value as? CallAction.CheckBeforeRepeating)?.clientTurnId })
    }

    @Test fun directHeaderIgnoresAnOlderTimeoutAfterTheNewerAnswer() {
        for (next in listOf(otto, rose)) {
            val call = overlappingRequests(next)
            call.startFirstWithoutReply()
            call.backend.answers(next.id, "Noon.")
            call.run(untilMs = 15_000)
            assertEquals(listOf("Noon."), call.speaker.spoken.map { it.text })
            assertEquals(call.transcript[1].directRequestId, call.transcript.last().turnId)
            call.run(untilMs = 190_000)
            call.checkTimeouts(next, 0)
            assertEquals(CallStatus(), call.engine.status)
        }
    }

    @Test fun directHeaderKeepsTheLatestTimeoutAfterAnOlderAnswer() {
        for (next in listOf(otto, rose)) {
            val call = overlappingRequests(next)
            call.backend.answers(otto.id, "Sunny.", afterMs = 30_000)
            call.backend.ignores(next.id)
            call.run(untilMs = 29_000)
            call.checkTimeouts(next, 1)
            call.run(untilMs = 40_000)
            assertEquals(listOf("Sunny."), call.speaker.spoken.map { it.text })
            assertEquals(call.transcript.first().directRequestId, call.transcript.last().turnId)
            assertEquals(CallStatus(unanswered = next), call.engine.status)
        }
    }

    @Test fun directHeaderKeepsRoseWhenOttoTimesOutLast() {
        val call = overlappingRequests(rose)
        call.startFirstWithoutReply()
        call.backend.ignores(rose.id)
        call.run(untilMs = 190_000)
        call.checkTimeouts(rose, 1, 0)
        assertEquals(CallStatus(unanswered = rose), call.engine.status)
    }

    @Test
    fun `"Rose, what's for dinner" moves the call to Rose, in her voice and her conversation`() {
        val call = call(chainOff)
        call.backend.answers("rose", "Lentil soup, and there's bread.")
        call.backend.answers("rose", "About forty minutes.")
        call.turn("Rose, what's for dinner", from = 1_000, to = 2_200)
        call.turn("how long will it take", from = 8_000, to = 9_000)

        call.run()

        assertEquals("both turns reach Rose's conversation, the second without naming her",
            listOf("rose" to "Rose, what's for dinner", "rose" to "how long will it take"),
            call.backend.received.map { it.botId to it.text })
        assertEquals("Otto receives nothing", emptyList<ReceivedTurn>(), call.backend.received.filter { it.botId == "otto" })
        assertEquals("Burooj hears Rose's replies in Rose's voice",
            listOf("Lentil soup, and there's bread." to "af_nicole", "About forty minutes." to "af_nicole"),
            call.speaker.spoken.map { it.text to it.voice })
        assertEquals("the call moved once, to Rose",
            listOf(rose), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
        assertEquals(listOf(Speaker.Burooj, Speaker.Bot("rose"), Speaker.Burooj, Speaker.Bot("rose")),
            call.transcript.map { it.speaker })
    }

    @Test
    fun `"tell Rose's sister I'm late" stays with Otto`() {
        val call = call(chainOff)
        call.backend.answers("otto", "I'll let her know.")
        call.turn("tell Rose's sister I'm late", from = 1_000, to = 2_400)

        call.run()

        assertEquals(listOf("otto" to "tell Rose's sister I'm late"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf("I'll let her know." to "am_michael"), call.speaker.spoken.map { it.text to it.voice })
        assertTrue("the call never moves", call.actions.none { it.value is CallAction.SwitchBot })
    }

    @Test
    fun `an unreachable plugin falls back to the phone's rules`() {
        val call = call(unreachable)
        call.backend.answers("rose", "Lentil soup.")
        call.turn("Rose, what's for dinner", from = 1_000, to = 2_200)

        call.run()

        assertEquals("the judge was asked, and failed", 1, call.actions.count { it.value is CallAction.AskJudge })
        assertEquals("the phone's rules moved the call to Rose", listOf("rose"), call.backend.received.map { it.botId })
        assertEquals(listOf("af_nicole"), call.speaker.spoken.map { it.voice })
    }

    @Test
    fun `a judge that never answers leaves the phone's rules to decide`() {
        val call = call(ScriptedJudge(latencyMs = 60_000).apply {
            answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(null))
        })
        call.backend.answers("rose", "Lentil soup.")
        call.turn("Rose, what's for dinner", from = 1_000, to = 2_200)

        call.run(untilMs = 30_000)

        val sent = call.backend.received.single()
        assertEquals("rose", sent.botId)
        assertTrue("the turn waited no longer than the judge's time limit",
            sent.at <= 2_400 + 250 + CallEngine.JUDGE_TIMEOUT_MS)
    }

    @Test
    fun `when the plugin's chain answers, its answer decides over the phone's rules`() {
        // "Rose, my sister, ..." opens like a call to Rose, and the rules would move the call. The
        // chain hears that she is the subject, and the call stays with Otto.
        val chain = ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(null)) }
        val call = call(chain)
        call.backend.answers("otto", "I'll book a table for three.")
        call.turn("Rose, my sister, is coming tonight, book a table", from = 1_000, to = 3_400)

        call.run()

        assertEquals(listOf("otto"), call.backend.received.map { it.botId })
        val asked = chain.asked.single() as JudgeQuestion.Addressed
        assertEquals("otto", asked.currentBotId)
        assertEquals("Rose, my sister, is coming tonight, book a table", asked.transcript)
    }

    @Test
    fun `a turn that names no other bot goes straight to the bot, without asking the judge`() {
        val call = call(ScriptedJudge())
        call.backend.answers("otto", "It's twenty past three.")
        call.turn("what time is it", from = 1_000, to = 2_000)

        call.run()

        assertTrue(call.actions.none { it.value is CallAction.AskJudge })
        val sent = call.backend.received.single()
        assertEquals("otto", sent.botId)
        assertEquals("sent as soon as the turn ends, as before T-215", 2_200 + 250, sent.at)
    }

    @Test
    fun `naming the bot the call is with keeps the call where it is`() {
        val call = call(chainOff)
        call.backend.answers("otto", "Sure.")
        call.turn("Otto, add milk to the list", from = 1_000, to = 2_200)

        call.run()

        assertEquals(listOf("otto"), call.backend.received.map { it.botId })
        assertTrue(call.actions.none { it.value is CallAction.SwitchBot })
    }

    @Test
    fun `after a switch, naming Otto moves the call back`() {
        val call = call(chainOff)
        call.backend.answers("rose", "Lentil soup.")
        call.backend.answers("otto", "Added.")
        call.turn("Rose, what's for dinner", from = 1_000, to = 2_200)
        call.turn("Otto, add lentils to the shopping list", from = 8_000, to = 9_600)

        call.run()

        assertEquals(listOf("rose", "otto"), call.backend.received.map { it.botId })
        assertEquals(listOf("af_nicole", "am_michael"), call.speaker.spoken.map { it.voice })
        assertEquals(listOf(rose, otto), call.actions.mapNotNull { (it.value as? CallAction.SwitchBot)?.bot })
    }

    @Test
    fun `a bot that is not on the call's roster is never switched to`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(ScriptedJudge().apply { answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("klaw")) })
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, roster = roster + CallBot("klaw", "Klaw")) }
            at(500) { CallEvent.Roster(it, roster) }
        }
        call.backend.answers("otto", "Noted.")
        call.turn("Klaw, ship it", from = 1_000, to = 2_000)

        call.run()

        assertEquals("Klaw left the roster, so the call stays with Otto", listOf("otto"), call.backend.received.map { it.botId })
    }

    @Test
    fun `the roster can arrive after the call starts`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chainOff)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct) }
            at(600) { CallEvent.Roster(it, roster) }
        }
        call.backend.answers("rose", "Lentil soup.")
        call.turn("Rose, what's for dinner", from = 1_000, to = 2_200)

        call.run()

        assertEquals(listOf("rose"), call.backend.received.map { it.botId })
    }

    @Test
    fun `hands-free, "Rose, what's for dinner" moves the call to Rose`() {
        val call = call(chainOff, handsFree = true)
        call.backend.answers("rose", "Lentil soup.")
        call.burooj.says("Rose, what's for dinner", fromMs = 1_000, toMs = 2_200)

        call.run(untilMs = 20_000)

        assertEquals(listOf("rose" to "Rose, what's for dinner"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf("af_nicole"), call.speaker.spoken.map { it.voice })
    }

    @Test
    fun `a second turn spoken while the judge is still thinking waits its turn and keeps its order`() {
        val chain = ScriptedJudge(latencyMs = 1_500).apply {
            answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed("rose"))
        }
        val call = call(chain, handsFree = true)
        call.backend.answers("rose", "Lentil soup.")
        call.backend.answers("rose", "Yes, there's bread.")
        call.burooj.says("Rose, what's for dinner", fromMs = 1_000, toMs = 2_000)
        call.burooj.says("and is there bread", fromMs = 2_800, toMs = 3_400)

        call.run(untilMs = 20_000)

        assertEquals(listOf("rose" to "Rose, what's for dinner", "rose" to "and is there bread"),
            call.backend.received.map { it.botId to it.text })
    }

    /** Where one push-to-talk turn saying [line] goes, on a fresh call with Otto and the chain off. */
    private fun whereGoes(line: String): String {
        val call = call(chainOff)
        listOf("otto", "rose", "cook").forEach { call.backend.answers(it, "Okay.") }
        call.turn(line, from = 1_000, to = 2_400)
        call.run()
        return call.backend.received.single().botId
    }

    @Test
    fun `talk about a bot, quoted or relational, stays with Otto`() {
        // Lines the PR #25 reviewers found moving the call (T-215 review).
        val about = listOf(
            "He said, \"Rose, what's for dinner?\" and I laughed.",
            "\"Rose, what's for dinner\" is what the note said.",
            "Hey, Rose said she'd be late.",
            "Cook any leftover rice before it goes bad.",
            "I'm meeting my sister, Rose, at six.",
            "Lunch with my friend Rose tomorrow, put it in the calendar.",
        )
        assertEquals(about.map { it to "otto" }, about.map { it to whereGoes(it) })
    }

    @Test
    fun `calls that look like those still move the call`() {
        val calls = listOf(
            "Hey Rose, what's for dinner?" to "rose",
            "\"Rose, what's for dinner\" is what I always ask. Rose, what is it tonight?" to "rose",
            "Cook, any leftover rice ideas?" to "cook",
            "Cook what can I make with leftover rice" to "cook",
            "Hey, Rose, did I log my run?" to "rose",
            "Hi Rose, my sister is visiting, what should we eat?" to "rose",
        )
        assertEquals(calls, calls.map { (line, _) -> line to whereGoes(line) })
    }

    @Test
    fun `ending the call while the judge is deciding still sends the turn, where the rules say`() {
        val call = call(ScriptedJudge(latencyMs = 60_000).apply {
            answers(JudgeQuestion.Addressed::class.java, JudgeAnswer.Addressed(null))
        })
        call.turn("Rose, remind me the plumber comes at nine", from = 1_000, to = 2_600)
        call.at(3_500) { CallEvent.EndRequested(it) }

        call.run(untilMs = 30_000)

        assertEquals("nothing Burooj said is lost when he hangs up",
            listOf("rose" to "Rose, remind me the plumber comes at nine"), call.backend.received.map { it.botId to it.text })
        assertEquals(listOf(Speaker.Burooj to "Rose, remind me the plumber comes at nine"), call.transcript.map { it.speaker to it.text })
        val ending = call.actions.map { it.value }
        assertTrue("the turn is sent before the call ends",
            ending.indexOfFirst { it is CallAction.SendVoiceTurn } < ending.indexOfFirst { it is CallAction.EndCall })
    }
}
