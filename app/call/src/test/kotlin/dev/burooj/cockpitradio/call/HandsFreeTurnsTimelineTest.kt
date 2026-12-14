package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-213: hands-free turns, as timelines (seam 1). Burooj talks without tapping; the engine decides
 * when each turn ends from the turn model's verdicts (Smart Turn), the keyword hits "send now" and
 * "hold on", or, as the fallback, a fixed pause (the pause slider). Verdicts and keyword hits are
 * scripted events: no audio, no models.
 *
 * Scripted audio-front timings (see [ScriptedBurooj]): a pause is confirmed 300 ms after Burooj
 * stops, its transcript is ready 250 ms after that, and the turn model's verdict 100 ms after it.
 */
class HandsFreeTurnsTimelineTest {
    private val otto = CallBot("otto", "Otto", voice = "af_heart")

    private fun handsFreeCall(settings: CallSettings = CallSettings(handsFree = true)) =
        CallTimeline(CallEngine("call-1")).apply {
            burooj.handsFree = true
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, settings) }
        }

    // Criterion 1: a mid-thought pause doesn't end the turn while the turn model says the speech is
    // incomplete.
    @Test
    fun `a mid-thought pause does not end the turn while the turn model says the speech is incomplete`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Added.")
        // A 2.4 s pause mid-thought: longer than the pause slider's 1.2 s, shorter than the turn
        // model's 3 s limit.
        call.burooj.says("I need you to add", fromMs = 1_000, toMs = 2_200, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("eggs and oat milk to my list", fromMs = 4_600, toMs = 6_400, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received one turn holding the whole thought",
            listOf("I need you to add eggs and oat milk to my list"), sent.map { it.text })
        assertTrue("the turn ended only after Burooj finished, not at the pause", sent.single().at > 6_400)
        assertEquals(TurnKind.Voice, sent.single().kind)
    }

    @Test
    fun `when the turn model says the speech is complete the turn ends at once`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "It's twenty past three.")
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received.single()
        assertEquals("what time is it", sent.text)
        // Pause confirmed at 2.3 s, transcript at 2.55 s: the turn goes as soon as both are in.
        assertEquals(2_550L, sent.at)
        assertEquals(listOf("It's twenty past three."), call.speaker.spoken.map { it.text })
    }

    @Test
    fun `a pause the turn model keeps calling unfinished still ends the turn at its limit`() {
        val call = handsFreeCall(CallSettings(handsFree = true, turnModelMaxPauseMs = 3_000))
        call.burooj.says("so the thing is", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)

        call.run()

        val sent = call.backend.received.single()
        assertEquals("so the thing is", sent.text)
        assertEquals("the turn ended 3 s into the pause", 5_000L, sent.at)
    }

    // Criterion 2, first half: "send now" ends the turn at once.
    @Test
    fun `send now ends the turn at once, even while the turn model says the speech is incomplete`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Done.")
        call.burooj.says("add eggs to my list send now", fromMs = 1_000, toMs = 3_000, turnModel = TurnModelSays.Incomplete)
        call.at(2_900) { CallEvent.KeywordHit(it, Keyword.SendNow) }

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received the turn without the command phrase",
            listOf("add eggs to my list"), sent.map { it.text })
        // Without "send now" the incomplete verdict would hold the turn until 6 s (3 s into the
        // pause). With it, the turn goes as soon as its transcript is ready.
        assertEquals("the turn ended as soon as its transcript was in", 3_550L, sent.single().at)
    }

    // Criterion 2, second half: "hold on" keeps the turn open past a pause.
    @Test
    fun `hold on keeps the turn open past a pause until Burooj carries on`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Added both.")
        call.burooj.says("add to my list, hold on", fromMs = 1_000, toMs = 2_400, turnModel = TurnModelSays.Complete)
        call.at(2_300) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        // 5 s of thinking: past the pause slider and past the turn model's 3 s limit.
        call.burooj.says("oat milk and eggs", fromMs = 7_400, toMs = 8_600, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals("one turn, holding both parts, without the command phrase",
            listOf("add to my list oat milk and eggs"), sent.map { it.text })
        assertTrue("the turn ended after Burooj carried on", sent.single().at > 8_600)
    }

    // The spotter and the transcript each catch the command phrases: these two guard the spotter
    // alone, for when the recogniser mishears the phrase.
    @Test
    fun `the spotter's send now ends the turn even when the transcript misses the phrase`() {
        val call = handsFreeCall()
        call.burooj.says("add eggs to my list", fromMs = 1_000, toMs = 3_000, turnModel = TurnModelSays.Incomplete)
        call.at(2_900) { CallEvent.KeywordHit(it, Keyword.SendNow) }

        call.run()

        val sent = call.backend.received.single()
        assertEquals("add eggs to my list", sent.text)
        assertEquals("the turn ended as soon as its transcript was in", 3_550L, sent.at)
    }

    @Test
    fun `the spotter's hold on keeps the turn open even when the transcript misses the phrase`() {
        val call = handsFreeCall()
        call.burooj.says("add to my list", fromMs = 1_000, toMs = 2_400, turnModel = TurnModelSays.Complete)
        call.at(2_300) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("oat milk and eggs", fromMs = 7_400, toMs = 8_600, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals("one turn, holding both parts",
            listOf("add to my list oat milk and eggs"), call.backend.received.map { it.text })
    }

    // On the S23+ the spotter reports a phrase about 650 ms after it is said, and the turn model's
    // verdict can come first (docs/proof/T-213, phone run 4). A transcript that ends in a command
    // phrase waits a moment for the spotter to confirm it.
    @Test
    fun `send now at the end of the transcript waits for the spotter, and is left out once it confirms`() {
        val call = handsFreeCall()
        // As on the phone: the turn model calls the stretch complete, and the spotter's hit comes
        // after the transcript.
        call.burooj.says("add oat milk to my list, send now", fromMs = 1_000, toMs = 3_000, turnModel = TurnModelSays.Complete)
        call.at(3_700) { CallEvent.KeywordHit(it, Keyword.SendNow) }

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received the turn without the command phrase",
            listOf("add oat milk to my list"), sent.map { it.text })
        assertEquals("the turn ended when the spotter confirmed the phrase", 3_700L, sent.single().at)
    }

    @Test
    fun `hold on at the end of the transcript holds the turn once the spotter confirms it`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose the meeting moved, hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
        call.at(2_700) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("to Thursday at ten", fromMs = 6_000, toMs = 7_000, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals("one turn, holding both parts, without the command phrase",
            listOf("tell Rose the meeting moved to Thursday at ten"), sent.map { it.text })
        assertTrue("the turn ended after Burooj carried on", sent.single().at > 7_000)
    }

    // Burooj's words are never taken for a command just because they end with one: losing them is
    // worse than missing a command now and then (provisional, T-213 review).
    @Test
    fun `hold on at the end of what Burooj says stays in the turn when the spotter does not confirm it`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose to hold on", fromMs = 1_000, toMs = 2_400, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received every word", listOf("tell Rose to hold on"), sent.map { it.text })
        // Transcript at 2.95 s; the spotter had a second to confirm the phrase, and didn't.
        assertEquals("the turn was not held for the phrase", 3_950L, sent.single().at)
    }

    @Test
    fun `send now at the end of what Burooj says stays in the turn when the spotter does not confirm it`() {
        val call = handsFreeCall()
        call.burooj.says("ask Rose if she can send now", fromMs = 1_000, toMs = 2_400, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals("Otto received every word", listOf("ask Rose if she can send now"), sent.map { it.text })
        assertEquals(3_950L, sent.single().at)
    }

    @Test
    fun `send now said on its own after a pause ends the turn without the spotter`() {
        val call = handsFreeCall()
        call.burooj.says("add eggs to my list", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("send now", fromMs = 2_600, toMs = 3_000, turnModel = TurnModelSays.Incomplete)

        call.run()

        val sent = call.backend.received
        assertEquals(listOf("add eggs to my list"), sent.map { it.text })
        assertEquals("the turn ended as soon as the phrase's transcript was in", 3_550L, sent.single().at)
    }

    @Test
    fun `hold on said on its own after a pause holds the turn without the spotter`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose the meeting moved", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("hold on", fromMs = 2_500, toMs = 2_900, turnModel = TurnModelSays.Complete)
        call.burooj.says("to Thursday at ten", fromMs = 7_000, toMs = 8_000, turnModel = TurnModelSays.Complete)

        call.run()

        val sent = call.backend.received
        assertEquals(listOf("tell Rose the meeting moved to Thursday at ten"), sent.map { it.text })
        assertTrue("the turn ended after Burooj carried on", sent.single().at > 8_000)
    }

    // The spotter lags, so a hit can arrive after the turn it was said in has ended. It must not
    // reach into the next turn (T-213 review, finding 1).
    @Test
    fun `a late send now from the last turn does not cut the next one short`() {
        val call = handsFreeCall()
        // The recogniser missed "send now", and the turn model ended the turn at 2.55 s.
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
        call.burooj.says("remind me", fromMs = 2_600, toMs = 3_400, turnModel = TurnModelSays.Incomplete)
        // The spotter's hit for the first turn arrives once Burooj has started the next.
        call.at(2_700) { CallEvent.KeywordHit(it, Keyword.SendNow) }
        call.burooj.says("to call the depot", fromMs = 4_600, toMs = 5_600, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("what time is it", "remind me to call the depot"), call.backend.received.map { it.text })
    }

    @Test
    fun `a late hold on from the last turn does not hold the next one`() {
        val call = handsFreeCall()
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
        call.burooj.says("and the date", fromMs = 2_600, toMs = 3_400, turnModel = TurnModelSays.Complete)
        call.at(2_700) { CallEvent.KeywordHit(it, Keyword.HoldOn) }

        call.run()

        val sent = call.backend.received
        assertEquals(listOf("what time is it", "and the date"), sent.map { it.text })
        assertEquals("the second turn ended at its own pause", 3_950L, sent.last().at)
    }

    @Test
    fun `hold on lets go after its own limit`() {
        val call = handsFreeCall(CallSettings(handsFree = true, holdOnMaxMs = 10_000))
        call.burooj.says("tell Rose, hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
        call.at(1_900) { CallEvent.KeywordHit(it, Keyword.HoldOn) }

        call.run()

        val sent = call.backend.received.single()
        assertEquals("tell Rose", sent.text)
        assertEquals(12_000L, sent.at)
    }

    // Criterion 3: the fallback, the pause slider, ends the turn after the set pause.
    @Test
    fun `with the pause slider the turn ends once the pause reaches the set length`() {
        val call = handsFreeCall(CallSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_500))
        call.backend.answers("otto", "I'll remind you at five.")
        // A 1 s pause, shorter than the slider: the turn carries on. The turn model's verdicts
        // play no part with this method.
        call.burooj.says("remind me", fromMs = 1_000, toMs = 1_800, turnModel = TurnModelSays.Complete)
        call.burooj.says("at five", fromMs = 2_800, toMs = 3_600, turnModel = TurnModelSays.Incomplete)

        call.run()

        val sent = call.backend.received
        assertEquals(listOf("remind me at five"), sent.map { it.text })
        assertEquals("the turn ended 1.5 s into the pause", 5_100L, sent.single().at)
    }

    @Test
    fun `in a hands-free call the talk control sends the turn now`() {
        val call = handsFreeCall()
        call.burooj.says("call the depot", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.at(2_700) { CallEvent.TalkPressed(it) }

        call.run()

        val sent = call.backend.received.single()
        assertEquals("call the depot", sent.text)
        assertEquals(2_700L, sent.at)
    }

    @Test
    fun `speech while Otto's reply plays is not taken as a turn`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Here is a long answer that keeps going for quite a while.", afterMs = 500)
        call.burooj.says("tell me about the week", fromMs = 1_000, toMs = 2_000)
        // Otto starts speaking at about 3.4 s and goes on for several seconds: this is his own
        // voice coming back, or Burooj talking over him, which barge-in (T-217) will judge.
        call.burooj.says("here is a long answer", fromMs = 3_600, toMs = 4_600)

        call.run()

        assertEquals(listOf("tell me about the week"), call.backend.received.map { it.text })
    }

    // The gate stays open through a hands-free call, so the status has to say more than that, or
    // the screen would read "Listening" while the bot is answering or speaking.
    @Test
    fun `a hands-free call's status follows the turn, not only the open gate`() {
        val call = handsFreeCall()
        call.backend.answers("otto", "Twenty past three.", afterMs = 1_200)
        call.burooj.says("what time is it", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)

        assertEquals(CallStatus(talking = true), call.run(untilMs = 500).engine.status)
        assertEquals(CallStatus(talking = true), call.run(untilMs = 1_500).engine.status)
        // The turn went at 2.55 s.
        assertEquals(CallStatus(asking = true), call.run(untilMs = 3_000).engine.status)
        assertEquals(CallStatus(speaking = true), call.run(untilMs = 3_900).engine.status)
        assertEquals(CallStatus(talking = true), call.run().engine.status)
    }

    // Once Burooj speaks again, a command from an earlier stretch of the same turn no longer acts:
    // he carried on. "Send now" and "hold on" are treated alike (T-213 re-review, Hydrogen 2).
    @Test
    fun `a send now heard as Burooj carries on does not end the turn early`() {
        val call = handsFreeCall()
        call.burooj.says("add eggs", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("and milk", fromMs = 2_600, toMs = 3_600, turnModel = TurnModelSays.Incomplete)
        // The recogniser missed the phrase; the spotter reports it 300 ms into the next stretch.
        call.at(2_900) { CallEvent.KeywordHit(it, Keyword.SendNow) }
        call.burooj.says("to my list", fromMs = 5_000, toMs = 6_000, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("add eggs and milk to my list"), call.backend.received.map { it.text })
    }

    @Test
    fun `a confirmed send now from the last stretch is left out but does not end the turn once Burooj carries on`() {
        val call = handsFreeCall()
        call.burooj.says("add eggs send now", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("and milk", fromMs = 2_600, toMs = 3_600, turnModel = TurnModelSays.Incomplete)
        call.at(3_000) { CallEvent.KeywordHit(it, Keyword.SendNow) }
        call.burooj.says("to my list", fromMs = 5_000, toMs = 6_000, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("add eggs and milk to my list"), call.backend.received.map { it.text })
    }

    // A hit for a phrase said on its own must not confirm an earlier stretch's trailing phrase
    // (T-213 re-review, Hydrogen 3).
    @Test
    fun `hold on said on its own does not take hold on off the stretch before it, transcript first`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose to hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("hold on", fromMs = 2_600, toMs = 2_900, turnModel = TurnModelSays.Complete)
        // The spotter's hit for the second "hold on", after its transcript (3450), while the first
        // is still unconfirmed.
        call.at(3_500) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("the line", fromMs = 7_000, toMs = 7_800, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("tell Rose to hold on the line"), call.backend.received.map { it.text })
    }

    // The spotter and the transcript race: either may come first (Sonnet's delta check, 2).
    @Test
    fun `hold on said on its own does not take hold on off the stretch before it, spotter first`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose to hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("hold on", fromMs = 2_600, toMs = 2_900, turnModel = TurnModelSays.Complete)
        // The spotter's hit for the second "hold on", before its transcript (3450): 800 ms into
        // that stretch, so it is that stretch's.
        call.at(3_400) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("the line", fromMs = 7_000, toMs = 7_800, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("tell Rose to hold on the line"), call.backend.received.map { it.text })
    }

    // Which stretch a hit belongs to is decided by when it came, before it is matched to a phrase
    // waiting for the spotter (Hydrogen's delta check, 1).
    @Test
    fun `a hit well into the next stretch is that stretch's, even while the last one's phrase waits`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose to hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("and, hold on, the kids too", fromMs = 2_600, toMs = 4_000, turnModel = TurnModelSays.Incomplete)
        // 900 ms into the second stretch, inside the first one's wait for the spotter (until 3550).
        call.at(3_500) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("that's all", fromMs = 8_000, toMs = 8_500, turnModel = TurnModelSays.Complete)

        call.run()

        // The first stretch keeps its words, and the second's "hold on" holds the turn past the
        // turn model's 3 s limit until Burooj carries on.
        assertEquals(listOf("tell Rose to hold on and, hold on, the kids too that's all"), call.backend.received.map { it.text })
    }

    // Once a later stretch with speech has ended, the last one's phrase can no longer be confirmed
    // (Hydrogen's delta check, 2).
    @Test
    fun `a later stretch ends the wait for the spotter on the one before`() {
        val call = handsFreeCall()
        call.burooj.says("tell Rose to hold on", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.burooj.says("please", fromMs = 2_600, toMs = 2_700, turnModel = TurnModelSays.Incomplete)
        // After the short second stretch's transcript (3250), inside the first one's wait (3550).
        call.at(3_400) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
        call.burooj.says("the line", fromMs = 7_000, toMs = 7_800, turnModel = TurnModelSays.Complete)

        call.run()

        assertEquals(listOf("tell Rose to hold on please the line"), call.backend.received.map { it.text })
    }

    // The talk control is Burooj's own "send now": it doesn't wait for the spotter (Sonnet 4).
    @Test
    fun `the talk control sends at once, even while a trailing phrase waits for the spotter`() {
        val call = handsFreeCall()
        call.burooj.says("add eggs to my list, send now", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Complete)
        call.at(2_700) { CallEvent.TalkPressed(it) }

        call.run()

        val sent = call.backend.received.single()
        // Unconfirmed by the spotter, the words stay.
        assertEquals("add eggs to my list, send now", sent.text)
        assertEquals(2_700L, sent.at)
    }

    // A phone call or another app taking the audio stops the microphone; the runtime reports it
    // as the talk control's release (T-213 review, finding 2).
    @Test
    fun `an interruption stops listening in a hands-free call, and what was heard still goes`() {
        val call = handsFreeCall()
        call.burooj.says("I need you to add", fromMs = 1_000, toMs = 2_000, turnModel = TurnModelSays.Incomplete)
        call.at(2_800) { CallEvent.TalkReleased(it) }
        // The microphone is off: this is never heard.
        call.burooj.says("eggs", fromMs = 4_000, toMs = 4_500, turnModel = TurnModelSays.Complete)

        call.run(untilMs = 3_000)
        assertEquals("the gate shut at the interruption",
            listOf(Timed(2_800L, CallAction.CloseGate)), call.actions.filter { it.value == CallAction.CloseGate })
        assertEquals("the screen no longer says it is listening", false, call.engine.status.talking)

        call.run()
        assertEquals("what was heard went as the turn, and nothing after",
            listOf("I need you to add"), call.backend.received.map { it.text })
        assertEquals(2_800L, call.backend.received.single().at)
    }

    @Test
    fun `after an interruption the talk control starts listening again`() {
        val call = handsFreeCall()
        call.at(500) { CallEvent.TalkReleased(it) }
        call.at(1_500) { CallEvent.TalkPressed(it) }
        call.burooj.says("what time is it", fromMs = 2_000, toMs = 3_000, turnModel = TurnModelSays.Complete)

        call.run(untilMs = 1_000)
        assertEquals(CallStatus(), call.engine.status)

        call.run()
        assertEquals(listOf(0L, 1_500L), call.actions.filter { it.value == CallAction.OpenGate }.map { it.at })
        assertEquals(listOf("what time is it"), call.backend.received.map { it.text })
    }

    @Test
    fun `a hands-free call opens the gate when it starts`() {
        val call = handsFreeCall()
        call.run()
        assertEquals(listOf(Timed(0L, CallAction.OpenGate)), call.actions.filter { it.value == CallAction.OpenGate })
    }

    // A late "hold on" (the transcript ending in it, or the spotter's hit, comes after Burooj has begun
    // speaking again) holds only until he does: "until Burooj speaks again" (T-213). The hold is released
    // when his next stretch is known to be speech, so the turn ends at the normal pause, not 30 s later.
    // No cue is ever reported sounding here, so the cue rules are inert: this is a T-213 rule, not a cue's
    // (T-219 changes it, openly). The test uses nothing of T-219's, so it also runs on main's code.
    @Test
    fun `a late hold on after Burooj has carried on ends at the normal pause, not after the hold's limit`() {
        val call = handsFreeCall().apply {
            backend.answers("otto", "It's twenty past three.", afterMs = 20_000)
            at(2_999) { CallEvent.SpeechStarted(it) }
            at(3_750) { CallEvent.KeywordHit(it, Keyword.HoldOn) }
            at(5_049) { CallEvent.SpeechStarted(it) } // he carries on
            at(5_216) { CallEvent.SpeechSegment(it, 2_999, 4_664, "yes") }
            at(6_040) { CallEvent.SpeechSegment(it, 5_049, 5_861, "what time is it") }
            ticks(everyMs = 500, untilMs = 40_000)
            run(untilMs = 40_000)
        }

        val sent = call.backend.received.single()
        assertEquals("yes what time is it", sent.text)
        // The pause after his last stretch (5.861 s) runs out at the turn model's limit, 3 s.
        assertEquals(8_861L, sent.at)
    }
}
