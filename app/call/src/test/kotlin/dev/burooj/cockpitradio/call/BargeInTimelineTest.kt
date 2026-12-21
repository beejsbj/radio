package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-217: barge-in, as timelines (seam 1; spec stories 37 and 38).
 *
 * A hands-free call. Otto's long reply plays from 4.57 s to about 11.4 s. When Burooj speaks over it, the reply ducks
 * in the same event the audio front reports his speech starting, well within one 32 ms frame. Then the judge decides:
 * "stop" cuts the reply and listens (what he asked for after "stop" is his turn); anything else, "mm-hm" or another
 * speaker, restores the volume. The judge here is the one a call uses, with the plugin's chain off: the phone's rules decide.
 */
class BargeInTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val roster = listOf(otto)

    /** The plugin answered 503 `no_judge`: its chain is off, the default. */
    private val chainOff = Judge { throw JudgeOff() } // as PluginJudge throws it for no_judge

    private val long = "Monday is sunny and warm, Tuesday brings light rain in the afternoon, and the rest of the week stays mild and dry."

    private fun call(
        enrolled: Boolean = true,
        style: BargeInStyle = BargeInStyle.DuckThenJudge,
        judge: Judge = chainOff,
        reply: String = long,
        startedLocked: Boolean = true,
    ) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, bargeIn = style)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = enrolled, startedLocked = startedLocked) }
        ticks(untilMs = 40_000)
        backend.answers("otto", reply)
        // Sent at 3.05 s; the reply is in at 4.27 s and its audio starts at 4.57 s.
        burooj.says("what's the weather this week", fromMs = 1_000, toMs = 2_500)
    }

    private fun CallTimeline.at(type: Class<out CallAction>): List<Long> = actions.filter { type.isInstance(it.value) }.map { it.at }
    private fun CallTimeline.sent(): List<String> = backend.received.map { it.text }
    private fun CallTimeline.interruptionsAsked(): List<String> =
        actions.mapNotNull { ((it.value as? CallAction.AskJudge)?.question as? JudgeQuestion.Interruption)?.transcript }

    @Test
    fun `the reply ducks within one frame of Burooj's speech`() {
        val call = call()
        call.burooj.says("mm-hm", fromMs = 6_000, toMs = 6_400)

        call.run(untilMs = 7_000)

        val started = call.events.filterIsInstance<CallEvent.SpeechStarted>().last().at
        val ducked = call.at(CallAction.DuckPlayback::class.java)
        assertEquals("one duck", 1, ducked.size)
        assertTrue("ducked ${ducked.single() - started} ms after his speech began, within one frame ($FRAME_MS ms)",
            ducked.single() - started in 0..FRAME_MS)
        assertTrue(call.speaker.ducked)
    }

    @Test
    fun `"mm-hm" restores the volume, and the reply plays on`() {
        val call = call()
        call.burooj.says("mm-hm", fromMs = 6_000, toMs = 6_400)

        call.run(untilMs = 20_000)

        assertEquals("the judge was asked about it", listOf("mm-hm"), call.interruptionsAsked())
        assertEquals("ducked at 6 s, restored when the judge answered", listOf(6_000L to true, 7_350L to false), call.speaker.volume)
        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals("\"mm-hm\" is not a turn", listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `"stop" cuts the reply and listens`() {
        val call = call()
        call.backend.answers("otto", "The weekend looks dry.")
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_400)
        call.burooj.says("what about the weekend", fromMs = 9_000, toMs = 10_500)

        call.run(untilMs = 9_000)
        assertEquals("cut when the judge answered", listOf(7_350L), call.speaker.stoppedAt)
        assertEquals("and listening", CallStatus(talking = true), call.engine.status)
        call.run(untilMs = 20_000)

        assertEquals("\"stop\" itself is not sent; what he says next is",
            listOf("what's the weather this week", "what about the weekend"), call.sent())
    }

    @Test
    fun `"stop" said with the next words keeps them as his turn`() {
        val call = call()
        call.backend.answers("otto", "The weekend looks dry.")
        call.burooj.says("stop, what about the weekend", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 20_000)

        assertEquals(listOf(8_450L), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week", "what about the weekend"), call.sent())
        assertEquals("sent as the reply is cut", 8_450L, call.backend.received.last().at)
    }

    @Test
    fun `another speaker is ignored`() {
        val call = call()
        call.burooj.someoneElseSays("and in other news tonight", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 20_000)

        assertEquals("ducked at its start, restored once the front found it wasn't Burooj",
            listOf(6_000L to true, 8_050L to false), call.speaker.volume)
        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals("the judge never hears another voice", emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `the bot's own reply, with no one talking, never ducks`() {
        val call = call()

        call.run(untilMs = 20_000)

        assertEquals(listOf(long), call.speaker.spoken.map { it.text })
        assertEquals("no duck, no cut", emptyList<Pair<Long, Boolean>>(), call.speaker.volume)
        assertTrue(call.actions.none { it.value is CallAction.DuckPlayback || it.value is CallAction.StopPlayback })
    }

    @Test
    fun `the reply's own words heard back restore it, unjudged and unsent`() {
        // No voice enrolled, so nothing tells the echo canceller's leftovers from Burooj by voice.
        val call = call(enrolled = false)
        call.burooj.someoneElseSays("light rain in the afternoon", fromMs = 7_000, toMs = 8_200)

        call.run(untilMs = 20_000)

        assertEquals(listOf(7_000L to true, 8_750L to false), call.speaker.volume)
        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals("not asked about", emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `a cue's own words heard over the reply restore it, unjudged`() {
        val call = call(enrolled = false)
        // A cue sounds over the reply, and the echo canceller lets the end of it through.
        call.at(6_000) { CallEvent.CueSounding(it, true, "Working on it.") }
        call.at(6_900) { CallEvent.CueSounding(it, false, "Working on it.") }
        call.burooj.someoneElseSays("on it", fromMs = 6_200, toMs = 6_600)

        call.run(untilMs = 20_000)

        assertEquals("restored when its transcript is in", listOf(6_200L to true, 7_150L to false), call.speaker.volume)
        assertEquals("not asked about", emptyList<String>(), call.interruptionsAsked())
    }

    @Test
    fun `a slow judge leaves the phone's rules to decide`() {
        // The chain answers every question in 6 s; past the 4 s limit the phone's rules decide.
        val slow = Judge { q ->
            when (q) {
                is JudgeQuestion.Addressed -> AddressingRules.addressed(q.transcript, q.currentBotId, q.bots)
                else -> JudgeAnswer.Interruption.PlaysOn
            }
        }
        val call = call(judge = slow)
        call.judgeLatencyMs = 6_000
        // Under Admission.Isolated (T-312) the first turn waits out its verdict: at 7.05 s the 4 s limit passes, and
        // before the call knows the judge is on that lets it go. Its reply plays from about 8.57 s to about 15.4 s.
        call.burooj.says("stop", fromMs = 9_000, toMs = 9_400)

        call.run(untilMs = 30_000)

        // Its segment is in at 9.95 s; at 13.95 s the rules say "stop", before the chain's "mm-hm" would come.
        assertEquals(listOf(9_000L to true), call.speaker.volume)
        assertEquals(listOf(13_950L), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `with barge-in off, speech over a reply is ignored as before`() {
        val call = call(style = BargeInStyle.Off)
        call.burooj.says("stop, what about the weekend", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 20_000)

        assertEquals(emptyList<Pair<Long, Boolean>>(), call.speaker.volume)
        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `"stop at once" ducks as Burooj speaks and cuts once his words are in, and they are his turn`() {
        val call = call(style = BargeInStyle.StopAtOnce)
        call.backend.answers("otto", "The weekend looks dry.")
        call.burooj.says("what about the weekend", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 20_000)

        assertEquals("ducked at his first word", listOf(6_000L to true), call.speaker.volume)
        assertEquals("cut when his words are in, with no judge", listOf(8_050L), call.speaker.stoppedAt)
        assertEquals("never asked", emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week", "what about the weekend"), call.sent())
    }

    @Test
    fun `"stop at once" never cuts for the reply's own words heard back`() {
        val call = call(enrolled = false, style = BargeInStyle.StopAtOnce)
        call.burooj.someoneElseSays("light rain in the afternoon", fromMs = 7_000, toMs = 8_200)

        call.run(untilMs = 20_000)

        assertEquals(listOf(7_000L to true, 8_750L to false), call.speaker.volume)
        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `"stop at once" never cuts for a cue's own words heard over the reply`() {
        val call = call(enrolled = false, style = BargeInStyle.StopAtOnce)
        call.at(6_000) { CallEvent.CueSounding(it, true, "Working on it.") }
        call.at(6_900) { CallEvent.CueSounding(it, false, "Working on it.") }
        call.burooj.someoneElseSays("on it", fromMs = 6_200, toMs = 6_600)

        call.run(untilMs = 20_000)

        assertEquals(listOf(6_200L to true, 7_150L to false), call.speaker.volume)
        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week"), call.sent())
    }

    // Round 2 (PR #42): the echo rule pulls two ways, and both must hold.

    @Test
    fun `the reply's own words misheard, starting with a stop phrase, never cut it and are never sent`() {
        // Opus's probe P1 (T-309 story 20: Radio never interrupts itself). No voice enrolled; one word misheard.
        val call = call(enrolled = false,
            reply = "Sorry, I had that backwards. No, wait, Tuesday is dry, and the rain comes on Wednesday afternoon instead of Tuesday.")
        call.burooj.someoneElseSays("no wait tuesday is try", fromMs = 6_800, toMs = 7_800)

        call.run(untilMs = 20_000)

        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals("restored once its words are in", listOf(6_800L to true, 8_350L to false), call.speaker.volume)
        assertEquals("nothing sent but the first turn", listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `a bare "wait" cuts a reply that says "wait" itself`() {
        // Sonnet's case: the word he reaches for is one the reply used.
        val call = call(reply = "Wait a moment while I check. Monday is sunny and warm, Tuesday brings light rain in the afternoon.")
        call.burooj.says("wait", fromMs = 6_000, toMs = 6_400)

        call.run(untilMs = 20_000)

        assertEquals(listOf("wait"), call.interruptionsAsked())
        assertEquals("cut when the rules answered", listOf(7_350L), call.speaker.stoppedAt)
        assertEquals("\"wait\" is not a turn", listOf("what's the weather this week"), call.sent())
    }

    @Test
    fun `a stop said with the usual tails cuts the reply and sends nothing`() {
        for (said in listOf("hold on a second", "stop talking", "wait wait wait", "stop it", "Hold on, hold on", "hold on a sec")) {
            val call = call()
            call.burooj.says(said, fromMs = 6_000, toMs = 6_900)

            call.run(untilMs = 20_000)

            assertEquals(said, listOf(7_850L), call.speaker.stoppedAt)
            assertEquals(said, listOf("what's the weather this week"), call.sent())
        }
    }

    @Test
    fun `"Otto, stop", "please stop" and "um, stop" cut the reply`() {
        for (said in listOf("Otto, stop", "please stop", "um, stop")) {
            val call = call()
            call.burooj.says(said, fromMs = 6_000, toMs = 6_600)

            call.run(untilMs = 20_000)

            assertEquals(said, listOf(7_550L), call.speaker.stoppedAt)
            assertEquals(said, listOf("what's the weather this week"), call.sent())
        }
    }

    // Round 2: a stretch spoken over a reply that never gets its verdict must not linger.

    @Test
    fun `another app taking the audio mid-stretch restores the reply, and a later line is sent once`() {
        // Opus's probe P2: "hmm" over the reply, the audio taken, Send now, then a line with no reply playing.
        val call = call()
        call.burooj.says("hmm", fromMs = 6_000, toMs = 6_400)
        call.at(6_200) { CallEvent.TalkReleased(it) }
        call.at(8_000) { CallEvent.TalkPressed(it) }
        call.burooj.says("wait, what about Friday", fromMs = 15_000, toMs = 16_500)

        call.run(untilMs = 30_000)

        assertEquals("restored when the gate closed", listOf(6_000L to true, 6_200L to false), call.speaker.volume)
        assertEquals("a line with no reply playing is not the barge-in's", emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week", "wait, what about Friday"), call.sent())
    }

    @Test
    fun `hands-free switched off mid-stretch restores the reply, and a later line is sent once`() {
        val call = call()
        val on = CallSettings(handsFree = true, gateQuietMs = 10_000)
        call.burooj.says("mm-hm", fromMs = 6_000, toMs = 6_400)
        call.at(6_100) { CallEvent.SettingsChanged(it, on.copy(handsFree = false)) }
        call.at(8_000) { CallEvent.SettingsChanged(it, on) }
        call.burooj.says("wait what about the weekend", fromMs = 15_000, toMs = 16_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf(6_000L to true, 6_100L to false), call.speaker.volume)
        assertEquals(emptyList<String>(), call.interruptionsAsked())
        assertEquals(listOf("what's the weather this week", "wait what about the weekend"), call.sent())
    }

    @Test
    fun `speech over a reply whose words never come is never a later line's`() {
        // The front reports speech starting over the reply, and no transcript ever follows it (round 2, mutation M8):
        // a line said long after, with no reply playing, is never claimed by the barge-in, so never judged as a stop
        // with its rest sent. (That line is still lost, but not here: the turn rules' one-shot "ignore the stretch over
        // the reply" flag takes the next segment, as before T-217. Noted on T-313 with Opus's item 3, the same flag.)
        val call = call()
        call.at(6_000) { CallEvent.SpeechStarted(it) }
        call.burooj.says("wait, what about Friday", fromMs = 15_000, toMs = 16_500)

        call.run(untilMs = 30_000)

        assertEquals("not the barge-in's", emptyList<String>(), call.interruptionsAsked())
        assertTrue("nothing sent from it as a stop's rest", call.sent().none { it == "what about Friday" })
    }

    @Test
    fun `a "stop" decided after its reply ended never cuts the next one`() {
        // Opus's item 4: the ducked reply ends while the judge decides, and the next reply starts.
        val call = call(reply = "Sunny all week, with a light wind.")
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Interruption) 2_000L else null }
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        // Over the first reply (4.57 s to 6.61 s); its verdict comes at 7.65 s, while the second reply plays.
        call.burooj.says("stop", fromMs = 4_800, toMs = 5_100)

        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "and tomorrow"), call.sent())
        assertEquals(2, call.speaker.spoken.size)
        assertEquals("the second reply plays to its end", emptyList<Long>(), call.speaker.stoppedAt)
    }

    // Round 3 (PR #42): a correction of his that repeats the reply's words is his stop, never its echo.

    private val flight = "Should I book the flight to Boston on Friday morning for you? I can hold a seat on the later one too."
    private val email = "I'll send the email to Sarah about the budget meeting now, and copy in the finance team as well."

    @Test
    fun `"wait" with a correction that repeats the reply cuts it and sends the correction, enrolled or not`() {
        // Opus's round-3 blocker: 6 of its 8 words are the reply's, in order.
        for (enrolled in listOf(true, false)) {
            val call = call(enrolled = enrolled, reply = flight)
            call.backend.answers("otto", "Saturday it is.")
            call.burooj.says("wait, book the flight to Boston on Saturday", fromMs = 6_000, toMs = 7_500)

            call.run(untilMs = 20_000)

            assertEquals("enrolled=$enrolled", listOf(8_450L), call.speaker.stoppedAt)
            assertEquals("enrolled=$enrolled", listOf("what's the weather this week", "book the flight to Boston on Saturday"), call.sent())
        }
    }

    @Test
    fun `"stop" with a correction that repeats the reply cuts it and sends the correction, enrolled or not`() {
        for (enrolled in listOf(true, false)) {
            val call = call(enrolled = enrolled, reply = email)
            call.backend.answers("otto", "Sam it is.")
            call.burooj.says("stop, send the email to Sam about the budget", fromMs = 6_000, toMs = 7_500)

            call.run(untilMs = 20_000)

            assertEquals("enrolled=$enrolled", listOf(8_450L), call.speaker.stoppedAt)
            assertEquals("enrolled=$enrolled", listOf("what's the weather this week", "send the email to Sam about the budget"), call.sent())
        }
    }

    @Test
    fun `his voice, verified, questioning the reply's own "wait" cuts it`() {
        // Sonnet's item 1: "wait, is Tuesday dry?" over "...No, wait, Tuesday is dry...". The gate has said it is his.
        val call = call(reply = "Sorry, I had that backwards. No, wait, Tuesday is dry, and the rain comes on Wednesday afternoon instead of Tuesday.")
        call.backend.answers("otto", "Yes, dry all day.")
        call.burooj.says("no wait tuesday is dry", fromMs = 6_800, toMs = 7_800)

        call.run(untilMs = 20_000)

        assertEquals("his own words, though the reply's too", listOf(8_750L), call.speaker.stoppedAt)
        assertEquals(listOf("what's the weather this week", "tuesday is dry"), call.sent())
    }

    @Test
    fun `a short echo of the reply's own stop phrase, misheard, never cuts it and is never sent`() {
        // Opus's item 2, unenrolled: two or three words, one a letter off.
        for ((reply, heard) in listOf(
            "Let me check. Wait, Tuesday is dry, and the rain comes on Wednesday instead." to "wait tuesdy",
            "Okay. Never mind, Tuesday is dry, and the rain comes on Wednesday instead." to "never mind tuesdy",
            "Let me check. No, wait, Tuesday is dry, and the rain comes on Wednesday instead." to "no wait tuesdays",
        )) {
            val call = call(enrolled = false, reply = reply)
            call.burooj.someoneElseSays(heard, fromMs = 6_800, toMs = 7_300)

            call.run(untilMs = 20_000)

            assertEquals(heard, emptyList<Long>(), call.speaker.stoppedAt)
            assertEquals(heard, listOf(6_800L to true, 7_850L to false), call.speaker.volume)
            assertEquals(heard, listOf("what's the weather this week"), call.sent())
        }
    }

    @Test
    fun `a duck whose words never come gives the volume back after the watchdog`() {
        // Sonnet's item 5: speech began over the reply, and no transcript ever followed.
        val call = call(reply = longer)
        call.at(6_000) { CallEvent.SpeechStarted(it) }

        call.run(untilMs = 20_000)

        assertEquals(listOf(6_000L to true, 6_000L + BargeIn.DUCK_WATCHDOG_MS to false), call.speaker.volume)
        assertEquals("never cut", emptyList<Long>(), call.speaker.stoppedAt)
    }

    @Test
    fun `a stretch longer than the watchdog still cuts the reply once its words are in`() {
        val call = call(reply = longer)
        call.backend.answers("otto", "Thursday on the coast is windy.")
        call.burooj.says("stop, I need the forecast for the coast on Thursday morning, and whether the ferry will run",
            fromMs = 6_000, toMs = 16_200)

        call.run(untilMs = 30_000)

        assertEquals("turned down, then back up while he still spoke", listOf(6_000L to true, 16_000L to false), call.speaker.volume)
        assertEquals("cut once his words were in", listOf(17_150L), call.speaker.stoppedAt)
        assertEquals("I need the forecast for the coast on Thursday morning, and whether the ferry will run", call.sent().last())
    }

    /** A reply that plays from 4.57 s to about 18.8 s. */
    private val longer = "Monday is sunny and warm, Tuesday brings light rain in the afternoon, Wednesday clears by noon, " +
        "Thursday turns windy with gusts along the coast, Friday is cool and bright, and the weekend stays mild and dry with a light breeze."

    companion object {
        /** One audio frame: 512 samples at 16 kHz. */
        const val FRAME_MS = 32L
    }

    // T-355 (CodeRabbit on #42; Opus on #53): what a stop leaves, and what plays after it.

    @Test
    fun `a stop's words decided while a newer line is under way join it, and wait for its end`() {
        // Item 2: the reply ends and he starts again before the verdict lands; the saved words mustn't end his new line.
        val call = call(reply = "Sunny all week, with a light wind.")
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Interruption) 2_000L else null }
        // Over the reply (4.57 s to 6.61 s); its segment is in at 6.35 s and the verdict comes at 8.35 s.
        call.burooj.says("stop, what about Friday", fromMs = 4_800, toMs = 5_800)
        call.burooj.says("and Saturday too", fromMs = 7_500, toMs = 9_500)

        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "what about Friday and Saturday too"), call.sent())
        assertTrue("sent after he finished", call.backend.received.last().at > 9_500)
    }

    @Test
    fun `a stop's words survive a newer stretch over the next reply`() {
        // Item 3, CodeRabbit's five steps: the next reply's ignored stretch must not swallow the stop's own words.
        val call = call(reply = "Sunny all week, with a light wind.")
        call.judgeLatencyFor = { q -> if (q is JudgeQuestion.Interruption) 2_000L else null }
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        // Over the first reply; the verdict comes at 8.35 s, after the second reply began (6.61 s) and a stretch over
        // it began (7.5 s), and before that stretch's words (9.15 s).
        call.burooj.says("stop, what about Friday", fromMs = 4_800, toMs = 5_800)
        call.burooj.says("mm-hm", fromMs = 7_500, toMs = 8_600)

        call.run(untilMs = 30_000)

        assertEquals(listOf("what's the weather this week", "and tomorrow", "what about Friday"), call.sent())
    }

    private fun replyWithCardQueued(locked: Boolean) = call(startedLocked = locked).apply {
        at(5_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "start a timer")) }
        burooj.says("stop", fromMs = 6_000, toMs = 6_300)
    }

    private fun CallTimeline.cardSpeechAt(prompt: String) = actions.single {
        (it.value as? CallAction.Speak)?.text == "Otto wants to start a timer. $prompt"
    }.at

    @Test
    fun `a stop over a reply holds the queued card for ten seconds`() {
        val call = replyWithCardQueued(locked = false).run(untilMs = 30_000)

        assertEquals(long, call.speaker.spoken.first().text)
        assertEquals(listOf(7_250L), call.speaker.stoppedAt)
        assertEquals(17_250L, call.cardSpeechAt("Yes or no?"))
        assertEquals(listOf("what's the weather this week"), call.sent())
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test
    fun `a named request while an aside is held renews the queued card hold without answering it`() {
        val call = CallTimeline(CallEngine("call-1")).apply {
            judge = FallbackJudge(chain = null)
            burooj.handsFree = true
            burooj.checksVoice = true
            val settings = CallSettings(handsFree = true, withoutJudge = WithoutJudge.NameOnly)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster, ownVoice = true, startedLocked = false) }
            backend.answers("otto", long)
            burooj.says("Otto, check the weather", 1_000, 2_500)
            at(5_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "start a timer")) }
            burooj.says("stop", 6_000, 6_300)
            burooj.says("pass the salt", 9_000, 9_500)
            burooj.says("Otto, check Friday", 14_000, 15_000)
            ticks(untilMs = 30_000)
        }.run(untilMs = 30_000)

        assertEquals(listOf("Otto, check the weather", "Otto, check Friday"), call.sent())
        assertTrue(call.backend.cardAnswers.isEmpty())
        assertEquals(25_550L, call.cardSpeechAt("Yes or no?"))
    }

    @Test
    fun `turns after stopping a reply renew the queued card hold only up to one minute`() {
        val call = replyWithCardQueued(locked = true)
        for (from in 12_000L..60_000L step 8_000L)
            call.burooj.says("what about Friday", fromMs = from, toMs = from + 1_200)

        call.run(untilMs = 80_000)

        assertEquals(67_250L, call.cardSpeechAt("Approve it on the phone."))
    }

    @Test
    fun `after a stop, the next queued reply waits for a gap`() {
        // Item 7: he stopped one reply; the one queued behind it doesn't start the moment it is cut.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)

        call.run(untilMs = 40_000)

        val cut = call.speaker.stoppedAt.single()
        val next = call.speaker.spoken.single { it.text.startsWith("And tomorrow") }.at
        assertTrue("the queued reply began at $next, the stop cut at $cut", next >= cut + SpokenApprovals.STOP_HOLD_MS)
    }

    @Test
    fun `after a stop, the queued reply waits past his turns, but not past a minute`() {
        // Item 7 with item 6's cap: each turn of his renews the hold, up to 60 s from the stop.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)
        for (from in 12_000L..96_000L step 8_000L) call.burooj.says("what's on my list", fromMs = from, toMs = from + 1_200)
        call.ticks(untilMs = 120_000)

        call.run(untilMs = 120_000)

        val cut = call.speaker.stoppedAt.first()
        val next = call.speaker.spoken.first { it.text.startsWith("And tomorrow") }.at
        assertTrue("began at $next, the stop cut at $cut", next in (cut + 60_000)..(cut + 70_000))
    }

    @Test
    fun `two replies queued behind the one he stops keep their order across ticks`() {
        // A tick that moves a held reply to the back would swap the two on every tick.
        for (extraTick in listOf(false, true)) {
            val call = CallTimeline(CallEngine("call-1")).apply {
                judge = FallbackJudge(chain = null)
                burooj.handsFree = true
                burooj.checksVoice = true
                val settings = CallSettings(handsFree = true, cues = false)
                at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster,
                    ownVoice = true, startedLocked = true, protectDirect = true) }
                backend.answers("otto", long, afterMs = 5_000)
                backend.answers("otto", "Tuesday is wet.", afterMs = 4_500)
                backend.answers("otto", "Wednesday is dry.", afterMs = 3_500)
                burooj.says("Otto, what about Monday", 1_000, 1_600)
                burooj.says("Otto, what about Tuesday", 3_000, 3_600)
                burooj.says("Otto, what about Wednesday", 5_000, 5_600)
                burooj.says("stop", 10_500, 10_850)
                ticks(untilMs = 28_000)
                if (extraTick) at(15_500) { CallEvent.Tick(it) }
            }.run(untilMs = 28_000)

            val cut = call.speaker.stoppedAt.single()
            val completed = call.events.filterIsInstance<CallEvent.Run>().count { it.at < cut && it.event is RunEvent.TurnCompleted }
            assertEquals("both other answers arrived before the cut", 3, completed)
            assertEquals("extra tick: $extraTick", listOf(long, "Tuesday is wet.", "Wednesday is dry."), call.speaker.spoken.map { it.text })
            val due = cut + StopHold.HOLD_MS
            assertTrue(call.speaker.spoken[1].at in due..(due + 1_500))
        }
    }

    @Test
    fun `after a stop, a held reply waits for a turn he began inside the hold, and a reply to that turn plays as usual`() {
        // Round 1, B1: he stops, pauses to think, and starts a sentence just before the hold runs out. The reply held
        // by the stop waits for him to finish, then for the hold his turn renews; the reply to his new turn plays at once.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.backend.answers("otto", "Saturday is the clearer day.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)
        call.burooj.says("what about the weekend, is Saturday any better than Sunday", fromMs = 15_000, toMs = 22_000)

        call.run(untilMs = 50_000)

        val cut = call.speaker.stoppedAt.single()
        assertTrue("his turn began inside the hold (cut at $cut)", 15_000 < cut + StopHold.HOLD_MS)
        val sent = call.backend.received.single { it.text.startsWith("what about the weekend") }.at
        val answer = call.speaker.spoken.single { it.text.startsWith("Saturday") }.at
        assertTrue("the reply to his new turn plays as usual: sent at $sent, began at $answer", answer in (sent + 1_200)..(sent + 2_000))
        val held = call.speaker.spoken.single { it.text.startsWith("And tomorrow") }.at
        val due = sent + StopHold.HOLD_MS
        assertTrue("the held reply was due at $due and began at $held", held in due..(due + 1_500))
    }

    @Test
    fun `after a stop, a turn he began inside the hold keeps a held reply back only until the minute is up`() {
        // Round 1, B1 at the cap: a turn begun inside the hold and still under way at 60 s from the stop doesn't
        // stretch the hold past the minute.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)
        for (from in 12_000L..52_000L step 8_000L) call.burooj.says("what's on my list", fromMs = from, toMs = from + 1_200)
        call.burooj.says("and the one after that, and the one after that, and then the rest of it", fromMs = 60_000, toMs = 80_000)
        call.ticks(untilMs = 120_000)

        call.run(untilMs = 120_000)

        val cut = call.speaker.stoppedAt.first()
        val next = call.speaker.spoken.first { it.text.startsWith("And tomorrow") }.at
        assertTrue("began at $next, the stop cut at $cut", next in (cut + 60_000)..(cut + 61_500))
    }

    @Test
    fun `a reply held by a stop when the call ends reaches the transcript, unplayed`() {
        // Round 1 (Opus 2, Sonnet 2): End inside the hold never plays the held reply, but its words are on the screen.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)
        call.at(12_000) { CallEvent.EndRequested(it) }

        call.run(untilMs = 40_000)

        assertTrue("nothing played after the cut", call.speaker.spoken.none { it.text.startsWith("And tomorrow") })
        val line = call.transcript.single { it.text.startsWith("And tomorrow") }
        assertEquals(12_000L, line.at)
        assertEquals(Speaker.Bot("otto"), line.speaker)
        assertEquals("an unplayed reply cannot supply feedback words", null, line.turnId)
    }

    @Test
    fun `after a stop, a reply to a turn sent before it that comes in during the hold waits too`() {
        // The other path into the hold: nothing is playing when this reply arrives, so speakReply itself holds it.
        val call = call()
        call.backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.", afterMs = 5_000)
        call.burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        call.burooj.says("stop", fromMs = 6_000, toMs = 6_300)

        call.run(untilMs = 40_000)

        val cut = call.speaker.stoppedAt.single()
        val arrived = call.backend.received.single { it.text == "and tomorrow" }.at + 5_000
        assertTrue("the reply came in at $arrived, inside the hold from $cut", arrived in cut..(cut + StopHold.HOLD_MS))
        val next = call.speaker.spoken.single { it.text.startsWith("And tomorrow") }.at
        assertTrue("the reply began at $next, the stop cut at $cut", next >= cut + StopHold.HOLD_MS)
    }

    // #53 (T-342) merged in: a reply held by a stop and by Talk at once waits for both, and the stop's minute bounds
    // only the stop's hold. Stops happen hands-free, so each call switches to push-to-talk after the stop.

    /** The item-7 call: "and tomorrow"'s reply is queued behind the one he stops, and held by the stop. */
    private fun stoppedWithAReplyHeld(): CallTimeline = call().apply {
        backend.answers("otto", "And tomorrow stays mild and dry, with light wind in the afternoon.")
        burooj.says("and tomorrow", fromMs = 3_100, toMs = 3_600)
        burooj.says("stop", fromMs = 6_000, toMs = 6_300)
        ticks(untilMs = 120_000)
    }

    /** The call switches to push-to-talk at [atMs], and Burooj holds Talk down from [pressMs] to [releaseMs]. */
    private fun CallTimeline.talkDown(atMs: Long, pressMs: Long, releaseMs: Long) {
        at(atMs) {
            burooj.handsFree = false
            CallEvent.SettingsChanged(it, CallSettings(handsFree = false, gateQuietMs = 10_000, bargeIn = BargeInStyle.DuckThenJudge))
        }
        at(pressMs) { CallEvent.TalkPressed(it) }
        at(releaseMs) { CallEvent.TalkReleased(it) }
    }

    private fun CallTimeline.heldReplyAt(): Long = speaker.spoken.single { it.text.startsWith("And tomorrow") }.at

    @Test
    fun `a spoken turn begun with Talk during a stop hold renews it even when Talk comes up later`() {
        val call = stoppedWithAReplyHeld()
        call.talkDown(atMs = 8_000, pressMs = 16_000, releaseMs = 19_000)
        // Script these words after switching modes so the hands-free gate doesn't also report them.
        call.run(untilMs = 9_000)
        call.burooj.says("Otto, what about Saturday", 16_250, 18_750)
        call.run(untilMs = 40_000)

        val original = call.speaker.stoppedAt.single() + StopHold.HOLD_MS
        assertTrue("Talk straddles the hold ending at $original", 16_000 < original && original < 19_000)
        val sent = call.backend.received.single { it.text == "Otto, what about Saturday" }.at
        val due = sent + StopHold.HOLD_MS
        val held = call.heldReplyAt()
        assertTrue("the old reply was due at $due and began at $held", held in due..(due + 1_500))
    }

    @Test
    fun `a reply held by a stop and by Talk waits for Talk, when Talk is down longer`() {
        val call = stoppedWithAReplyHeld()
        call.talkDown(atMs = 8_000, pressMs = 9_000, releaseMs = 25_000)

        call.run(untilMs = 60_000)

        val cut = call.speaker.stoppedAt.single()
        assertTrue("the stop's hold ended first (cut at $cut)", cut + StopHold.HOLD_MS < 25_000)
        val next = call.heldReplyAt()
        assertTrue("began at $next; Talk was down until 25000", next in 25_000L..28_000L)
    }

    @Test
    fun `a reply held by a stop and by Talk waits for the stop's hold, when that is longer`() {
        val call = stoppedWithAReplyHeld()
        call.talkDown(atMs = 7_500, pressMs = 8_000, releaseMs = 9_000)

        call.run(untilMs = 60_000)

        val cut = call.speaker.stoppedAt.single()
        val next = call.heldReplyAt()
        assertTrue("began at $next; Talk was up at 9000, the stop cut at $cut", next in (cut + StopHold.HOLD_MS)..(cut + StopHold.HOLD_MS + 1_500))
    }

    /** Hands-free turns renew the stop's hold up to its minute, then the call switches to push-to-talk at 61 s. */
    private fun heldToTheMinute(releaseMs: Long): CallTimeline = stoppedWithAReplyHeld().apply {
        for (from in 12_000L..52_000L step 8_000L) burooj.says("what's on my list", fromMs = from, toMs = from + 1_200)
        burooj.says("what's on my list", fromMs = 58_000, toMs = 59_200)
        talkDown(atMs = 61_000, pressMs = 62_000, releaseMs = releaseMs)
    }

    @Test
    fun `with Talk up before the minute, a reply held by both plays at the stop's minute`() {
        val call = heldToTheMinute(releaseMs = 64_000)

        call.run(untilMs = 120_000)

        val cut = call.speaker.stoppedAt.first()
        val next = call.heldReplyAt()
        assertTrue("began at $next, the stop cut at $cut", next in (cut + StopHold.CAP_MS)..(cut + StopHold.CAP_MS + 1_500))
    }

    @Test
    fun `with Talk still down at the minute, a reply held by both waits for Talk`() {
        val call = heldToTheMinute(releaseMs = 75_000)

        call.run(untilMs = 120_000)

        val cut = call.speaker.stoppedAt.first()
        assertTrue("the minute came while Talk was down (cut at $cut)", cut + StopHold.CAP_MS < 75_000)
        val next = call.heldReplyAt()
        assertTrue("began at $next; Talk was down until 75000", next in 75_000L..78_000L)
    }

    // Same minute cap as B1, with only the wakes the engine asks for. The last
    // completed turn renews the hold to 63.75 s, short of the 67.25 s cap.
    private fun noPollCapCall(card: Boolean = false, protectDirect: Boolean = true) =
        CallTimeline(CallEngine("cap-wake")).apply {
            judge = FallbackJudge(chain = null)
            burooj.handsFree = true
            burooj.checksVoice = true
            val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, cues = false)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster,
                ownVoice = true, startedLocked = true, protectDirect = protectDirect) }
            backend.answers("otto", long)
            burooj.says("Otto, what's the weather this week", 1_000, 2_500)
            if (card) {
                at(5_500) { CallEvent.Run(it, RunEvent.ApprovalRequested("otto", "a_1", "start a timer")) }
            } else {
                backend.answers("otto", "And tomorrow stays mild and dry.")
                burooj.says("Otto, what about tomorrow", 3_100, 3_600)
            }
            burooj.says("stop", 6_000, 6_300)
            for (from in 12_000L..52_000L step 8_000L)
                burooj.says("Otto, what's on my list", from, from + 1_200)
        }

    @Test fun capWakeReleasesHeldReplyOnceDuringAnUnfinishedTurn() {
        val call = noPollCapCall()
        call.burooj.says("Otto, what about the rest of the week", 60_000, 80_000)
        call.run(untilMs = 65_000)
        val cap = call.speaker.stoppedAt.single() + StopHold.CAP_MS
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == 63_750L })
        assertEquals(listOf(long), call.speaker.spoken.map { it.text })

        call.run(untilMs = 85_000)
        assertEquals("the held reply starts once at the cap, before the caller finishes",
            listOf(cap + call.speaker.firstAudioMs),
            call.speaker.spoken.filter { it.text.startsWith("And tomorrow") }.map { it.at })
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == cap })
    }

    @Test fun capWakeLeavesCardUntilQuiet() {
        val call = noPollCapCall(card = true)
        // Move the deadline all the way to the cap so the card faces a real wake.
        call.burooj.says("Otto, what about Friday", 58_000, 59_200)
        call.burooj.says("Otto, what about the rest of the week", 60_000, 80_000)
        call.run(untilMs = 85_000)
        val cap = call.speaker.stoppedAt.single() + StopHold.CAP_MS
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == cap })
        assertTrue(call.cardSpeechAt("Approve it on the phone.") >= 80_000L)
        assertTrue(call.backend.cardAnswers.isEmpty())
    }

    @Test fun capWakeRespectsHeldTalk() {
        // Protected Direct keeps hands-free on. Use a call that can switch to Talk.
        val call = noPollCapCall(protectDirect = false)
        call.burooj.says("Otto, what about Friday", 58_000, 59_200)
        call.talkDown(atMs = 61_000, pressMs = 62_000, releaseMs = 75_000)
        call.run(untilMs = 80_000)
        val cap = call.speaker.stoppedAt.single() + StopHold.CAP_MS
        assertTrue(call.events.any { it is CallEvent.Tick && it.at == cap })
        assertEquals(75_000L + call.burooj.sttMs + call.speaker.firstAudioMs, call.heldReplyAt())
    }
}
