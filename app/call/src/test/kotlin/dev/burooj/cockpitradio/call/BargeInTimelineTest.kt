package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-217: barge-in, as timelines (seam 1; spec stories 37 and 38).
 *
 * A hands-free call. Otto's long reply plays from 4.57 s to about 11.4 s. When Burooj speaks over it, the reply ducks
 * in the same event the audio front reports his speech starting, well within one 32 ms frame. Then the judge decides:
 * "stop" cuts the reply and listens (what he said after "stop" is his turn), "mm-hm" restores the volume, and another
 * speaker is ignored. The judge here is the one a call uses, with the plugin's chain off: the phone's rules decide.
 */
class BargeInTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val roster = listOf(otto)

    /** The plugin answered 503 `no_judge`: its chain is off, the default. */
    private val chainOff = Judge { throw IllegalStateException("no_judge") }

    private val long = "Monday is sunny and warm, Tuesday brings light rain in the afternoon, and the rest of the week stays mild and dry."

    private fun call(
        enrolled: Boolean = true,
        style: BargeInStyle = BargeInStyle.DuckThenJudge,
        judge: Judge = chainOff,
    ) = CallTimeline(CallEngine("call-1")).apply {
        this.judge = FallbackJudge(judge)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, bargeIn = style)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = roster, ownVoice = enrolled) }
        ticks(untilMs = 40_000)
        backend.answers("otto", long)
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
                else -> JudgeAnswer.Interruption.Backchannel
            }
        }
        val call = call(judge = slow)
        call.judgeLatencyMs = 6_000
        // The first turn's watch also runs out (at 7.05 s), so the reply plays from 7.35 s to about 14.2 s.
        call.burooj.says("stop", fromMs = 8_000, toMs = 8_400)

        call.run(untilMs = 30_000)

        // Its segment is in at 8.95 s; at 12.95 s the rules say "stop", before the chain's "mm-hm" would come.
        assertEquals(listOf(8_000L to true), call.speaker.volume)
        assertEquals(listOf(12_950L), call.speaker.stoppedAt)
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
    fun `"stop at once" cuts the reply as soon as Burooj speaks, and his words are his turn`() {
        val call = call(style = BargeInStyle.StopAtOnce)
        call.backend.answers("otto", "The weekend looks dry.")
        call.burooj.says("what about the weekend", fromMs = 6_000, toMs = 7_500)

        call.run(untilMs = 20_000)

        assertEquals("cut at his first word", listOf(6_000L), call.speaker.stoppedAt)
        assertEquals(emptyList<Pair<Long, Boolean>>(), call.speaker.volume)
        assertEquals(listOf("what's the weather this week", "what about the weekend"), call.sent())
    }

    companion object {
        /** One audio frame: 512 samples at 16 kHz. */
        const val FRAME_MS = 32L
    }
}
