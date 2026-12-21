package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkCueInterruptionTest {
    private val otto = CallBot("otto", "Otto", voice = "am_michael")
    private val ask = "what's the weather this week"

    private fun overReply(
        text: String,
        enrolled: Boolean,
        cueDelayMs: Long = 0,
        style: BargeInStyle = BargeInStyle.DuckThenJudge,
        reply: String = "Monday around the station, I see rain in the afternoon, and the rest of the week stays mild and dry.",
    ) = CallTimeline(CallEngine("network")).apply {
        judge = FallbackJudge(null)
        burooj.handsFree = true
        burooj.checksVoice = enrolled
        val settings = CallSettings(handsFree = true, gateQuietMs = 10_000, bargeIn = style)
        at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings, roster = listOf(otto), ownVoice = enrolled) }
        ticks(untilMs = 20_000)
        backend.answers("otto", reply)
        burooj.says(ask, fromMs = 1_000, toMs = 2_500)
        cuePlaybackDelayMs = cueDelayMs
        at(6_000) { CallEvent.Connectivity(it, online = false) }
        at(6_500) { CallEvent.Connectivity(it, online = true) }
        burooj.says(text, fromMs = 6_200, toMs = 6_800)
        run(untilMs = 20_000)

        assertEquals(6_200L to true, speaker.volume.first())
        val cue = events.filterIsInstance<CallEvent.CueSounding>().single { it.sounding && it.phrase == Cue.NoSignal.phrase() }
        assertEquals("cue sounding by speech onset", cueDelayMs == 0L, cue.at <= 6_200L)
    }

    private fun playsOn(call: CallTimeline) {
        assertEquals(emptyList<Long>(), call.speaker.stoppedAt)
        assertEquals(listOf(true, false), call.speaker.volume.map { it.second })
        assertEquals(listOf(ask), call.backend.received.map { it.text })
    }

    @Test
    fun `stop after the network cue cuts only the reply without voice enrolment`() {
        val call = overReply("No signal. Stop.", enrolled = false)
        assertEquals(1, call.speaker.stoppedAt.size)
        assertEquals(listOf(ask), call.backend.received.map { it.text })
    }

    @Test
    fun `an enrolled yeah after the network cue lets the reply continue`() {
        playsOn(overReply("No signal. Yeah.", enrolled = true))
    }

    @Test
    fun `stop at once plays on when the cue and an acknowledgement both came from playback`() {
        playsOn(overReply("No signal. I see.", enrolled = false, style = BargeInStyle.StopAtOnce))
    }

    @Test
    fun `stop at once plays on when the cue and the forecast echo together`() {
        playsOn(overReply("No signal. Rain?", enrolled = false, style = BargeInStyle.StopAtOnce))
    }

    @Test
    fun `a verified caller can still question the forecast in the same words`() {
        val text = "No signal. Rain?"
        val call = overReply(text, enrolled = true, style = BargeInStyle.StopAtOnce)
        assertEquals(1, call.speaker.stoppedAt.size)
        assertEquals(listOf(ask, text), call.backend.received.map { it.text })
    }

    @Test
    fun `a real condition stays on the enrolled request`() {
        val text = "No signal? Restart the router."
        val call = overReply(text, enrolled = true)
        assertEquals(listOf(ask, text), call.backend.received.map { it.text })
    }

    private fun besideCue(words: String) = listOf("No signal. $words.", "$words. No signal.")

    @Test
    fun `a farewell beside a network cue ends the call instead of starting work`() {
        for (words in besideCue("Bye") + besideCue("Goodbye Otto")) {
            val call = overReply(words, enrolled = false, style = BargeInStyle.StopAtOnce)
            assertEquals(words, listOf(ask), call.backend.received.map { it.text })
            assertEquals(words, listOf(EndReason.Bye), call.actions.mapNotNull { (it.value as? CallAction.EndCall)?.reason })
        }
    }

    @Test
    fun `send now and hold on beside a network cue stay local while a reply plays`() {
        for (words in besideCue("Send now") + besideCue("Hold on")) {
            val call = overReply(words, enrolled = false, style = BargeInStyle.StopAtOnce)
            assertEquals(words, 1, call.speaker.stoppedAt.size)
            assertEquals(words, listOf(ask), call.backend.received.map { it.text })
        }
    }

    @Test
    fun `a bare stop still cuts a reply that contains the whole mixed recognition`() {
        for (style in listOf(BargeInStyle.StopAtOnce, BargeInStyle.DuckThenJudge)) {
            for (words in besideCue("Stop")) {
                val call = overReply(words, enrolled = false, style = style,
                    reply = "No signal means you should stop recording. Stop if the display shows no signal again.")
                assertEquals("$style $words", 1, call.speaker.stoppedAt.size)
                assertEquals(listOf(ask), call.backend.received.map { it.text })
            }
        }
    }

    @Test fun explicitStopAndFollowUpWithTheNetworkCue() = stopAndFollowUp(BargeInStyle.DuckThenJudge)
    @Test fun explicitStopAndFollowUpWithTheNetworkCueAtOnce() = stopAndFollowUp(BargeInStyle.StopAtOnce)

    private fun stopAndFollowUp(style: BargeInStyle) {
        val question = "What about Friday?"
        val condition = "Restart the router if there is no signal."
        for ((words, expected) in listOf(
            "No signal. Stop. $question" to question,
            "Stop. $question No signal." to question,
            "No signal. Pause! $question" to question,
            "No signal Stop. $question" to question,
            "no SIGNAL,  Stop, $question" to question,
            "NO SIGNAL Stop! $question" to question,
            "No signal stop what about Friday" to "what about Friday",
            "Stop. $question No signal" to question,
            "Stop what about Friday no signal" to "what about Friday",
            "Stop. What about Friday No signal." to "What about Friday",
            "Stop. What if there is no signal?" to "What if there is no signal?",
            "Stop. What happens with no signal?" to "What happens with no signal?",
            "Stop. Tell me if the screen shows no signal" to "Tell me if the screen shows no signal",
            "No signal Stop. $condition" to condition,
            "Stop. $condition" to condition,
        )) {
            val call = overReply(words, enrolled = false, style = style)
            assertEquals("$style $words", 1, call.speaker.stoppedAt.size)
            assertEquals("$style $words", listOf(ask, expected), call.backend.received.map { it.text })
        }
    }

    @Test
    fun `the cue cannot turn a longer instruction into a stop and a new request`() {
        playsOn(overReply("No signal. Stop the backup.", enrolled = false))
    }

    @Test
    fun `a cue queued but not yet sounding cannot expose a stop`() {
        playsOn(overReply("No signal. Stop.", enrolled = false, cueDelayMs = 400))
    }
}
