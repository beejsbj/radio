package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam 1 for voice messages (T-224): a scripted recording, played through the real [VoiceMessageRecorder].
 * Tests check what Burooj and the bot could observe: the transcript that is sent, when the microphone
 * runs, and what is kept for Burooj when a recording is cut short. No audio, no clock.
 */
class VoiceMessageTimelineTest {
    private val rose = CallBot("rose", "Rose")

    /** A recorder on Rose's conversation, played through scripted events. */
    private class Script(bot: CallBot, spoken: Boolean = false) {
        val recorder = VoiceMessageRecorder()
        val actions = mutableListOf<VoiceMessageAction>()
        var now = 0L

        init {
            handle(VoiceMessageEvent.Opened(0, bot, spokenTrigger = spoken))
        }

        fun handle(event: VoiceMessageEvent) {
            now = event.at
            actions += recorder.handle(event)
        }

        fun at(ms: Long, make: (Long) -> VoiceMessageEvent) = handle(make(ms))

        /** One stretch of speech: it starts, then ends with its transcript a moment later. */
        fun say(startMs: Long, endMs: Long, text: String) {
            handle(VoiceMessageEvent.SpeechStarted(startMs))
            handle(VoiceMessageEvent.SpeechSegment(endMs + 400, startMs, endMs, text))
        }

        val sent get() = actions.filterIsInstance<VoiceMessageAction.Send>()
        val micOpened get() = actions.count { it == VoiceMessageAction.OpenMic }
        val micClosed get() = actions.count { it == VoiceMessageAction.CloseMic }
        val drafts get() = actions.filterIsInstance<VoiceMessageAction.KeepAsDraft>()
        val status get() = recorder.status
    }

    // Tap to start, tap to stop ---------------------------------------------------------------

    @Test
    fun `tap to start and tap to stop sends what was said, once the last words are recognised`() {
        val s = Script(rose)
        s.at(1_000) { VoiceMessageEvent.ControlPressed(it) }
        s.at(1_080) { VoiceMessageEvent.ControlReleased(it) } // a tap: it keeps recording
        assertEquals(RecorderPhase.Recording, s.status.phase)
        assertEquals(1, s.micOpened)
        s.say(1_500, 4_000, "remind me to renew the passport")
        s.say(5_000, 6_500, "before the end of the month")
        assertEquals("remind me to renew the passport before the end of the month", s.status.text)
        assertTrue("nothing is sent until he stops", s.sent.isEmpty())

        s.at(7_000) { VoiceMessageEvent.ControlPressed(it) }
        s.at(7_050) { VoiceMessageEvent.ControlReleased(it) }

        assertEquals(listOf(VoiceMessageAction.Send(rose, "remind me to renew the passport before the end of the month")), s.sent)
        assertEquals(1, s.micClosed)
        assertEquals(RecorderPhase.Idle, s.status.phase)
    }

    @Test
    fun `stopping while the last stretch is still being recognised waits for it, so the last words are not lost`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_000, "buy cat food")
        s.at(3_000) { VoiceMessageEvent.SpeechStarted(it) } // still talking when he taps stop
        s.at(3_400) { VoiceMessageEvent.ControlPressed(it) }
        s.at(3_450) { VoiceMessageEvent.ControlReleased(it) }
        assertTrue("the last stretch is not recognised yet", s.sent.isEmpty())
        assertEquals(RecorderPhase.Finishing, s.status.phase)
        assertTrue("and the wait is bounded", s.actions.any { it is VoiceMessageAction.ScheduleTick })

        s.at(3_900) { VoiceMessageEvent.SpeechSegment(it, 3_000, 3_700, "and oat milk") }

        assertEquals(listOf(VoiceMessageAction.Send(rose, "buy cat food and oat milk")), s.sent)
    }

    @Test
    fun `a last stretch that never comes does not hold the message for ever`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_000, "buy cat food")
        s.at(3_000) { VoiceMessageEvent.SpeechStarted(it) }
        s.at(3_400) { VoiceMessageEvent.ControlPressed(it) }
        s.at(3_450) { VoiceMessageEvent.ControlReleased(it) }

        s.at(3_400 + VoiceMessageRecorder.FINISH_WAIT_MS + 1) { VoiceMessageEvent.Tick(it) }

        assertEquals(listOf(VoiceMessageAction.Send(rose, "buy cat food")), s.sent)
    }

    // Hold to talk ----------------------------------------------------------------------------

    @Test
    fun `hold to talk sends when he lets go`() {
        val s = Script(rose)
        s.at(1_000) { VoiceMessageEvent.ControlPressed(it) }
        assertEquals(1, s.micOpened)
        s.say(1_300, 3_000, "running late, start without me")
        s.at(3_600) { VoiceMessageEvent.ControlReleased(it) } // held for 2.6 s

        assertEquals(listOf(VoiceMessageAction.Send(rose, "running late, start without me")), s.sent)
        assertEquals(1, s.micClosed)
    }

    @Test
    fun `a press that is only a tap does not send, and the second tap does`() {
        val s = Script(rose)
        s.at(1_000) { VoiceMessageEvent.ControlPressed(it) }
        s.at(1_000 + VoiceMessageRecorder.HOLD_MS - 1) { VoiceMessageEvent.ControlReleased(it) }
        assertEquals(RecorderPhase.Recording, s.status.phase)
        assertTrue(s.sent.isEmpty())
        s.say(2_000, 3_000, "hello")
        s.at(4_000) { VoiceMessageEvent.ControlPressed(it) }
        assertEquals(listOf(VoiceMessageAction.Send(rose, "hello")), s.sent)
        s.at(4_060) { VoiceMessageEvent.ControlReleased(it) } // the release of the stopping tap changes nothing
        assertEquals(1, s.sent.size)
    }

    @Test
    fun `holding and saying nothing sends nothing`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(2_000) { VoiceMessageEvent.ControlReleased(it) }
        assertTrue(s.sent.isEmpty())
        assertEquals(RecorderPhase.Idle, s.status.phase)
        assertEquals(1, s.micClosed)
    }

    // Send now ---------------------------------------------------------------------------------

    @Test
    fun `saying send now sends the message without those words`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_500, "tell the landlord the heating is out")
        s.at(3_200) { VoiceMessageEvent.SpeechStarted(it) }
        s.at(3_500) { VoiceMessageEvent.KeywordHit(it, Keyword.SendNow) } // the spotter hears it first
        assertTrue("its own words are still being recognised", s.sent.isEmpty())
        s.at(4_000) { VoiceMessageEvent.SpeechSegment(it, 3_200, 3_700, "Send now.") }

        assertEquals(listOf(VoiceMessageAction.Send(rose, "tell the landlord the heating is out")), s.sent)
    }

    @Test
    fun `send now at the end of a stretch is cut off the message`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_500, "tell the landlord the heating is out, send now")

        assertEquals(listOf(VoiceMessageAction.Send(rose, "tell the landlord the heating is out")), s.sent)
    }

    @Test
    fun `send now heard without a spotter is still understood when it is a stretch of its own`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_500, "tell the landlord the heating is out")
        s.say(3_500, 4_200, "send now")
        assertEquals(listOf(VoiceMessageAction.Send(rose, "tell the landlord the heating is out")), s.sent)
    }

    @Test
    fun `send now with nothing before it sends nothing`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 1_500, "send now")
        assertTrue(s.sent.isEmpty())
        assertEquals(RecorderPhase.Idle, s.status.phase)
    }

    // Hey Rose, message: -----------------------------------------------------------------------

    @Test
    fun `hey Rose message starts a recording, and what follows is the message until send now`() {
        val s = Script(rose, spoken = true)
        assertEquals(RecorderPhase.Armed, s.status.phase)
        assertEquals("listening for the phrase while the conversation is open", 1, s.micOpened)
        s.say(1_000, 3_000, "Hey Rose, message: pick up the dry cleaning")
        assertEquals(RecorderPhase.Recording, s.status.phase)
        assertEquals("pick up the dry cleaning", s.status.text)
        s.say(4_000, 5_200, "and the parcel from next door")
        s.at(6_000) { VoiceMessageEvent.KeywordHit(it, Keyword.SendNow) }
        s.at(6_300) { VoiceMessageEvent.SpeechSegment(it, 5_800, 6_000, "send now") }

        assertEquals(listOf(VoiceMessageAction.Send(rose, "pick up the dry cleaning and the parcel from next door")), s.sent)
        assertEquals("and it goes on listening for the next one", RecorderPhase.Armed, s.status.phase)
        assertEquals("without closing the microphone between messages", 0, s.micClosed)
    }

    @Test
    fun `the phrase can stand alone, with the message in the next stretch`() {
        val s = Script(rose, spoken = true)
        s.say(1_000, 2_000, "hey rose message")
        assertEquals(RecorderPhase.Recording, s.status.phase)
        assertEquals("", s.status.text)
        s.say(3_000, 4_500, "the invoice is paid")
        s.say(5_000, 5_600, "send now")
        assertEquals(listOf(VoiceMessageAction.Send(rose, "the invoice is paid")), s.sent)
    }

    @Test
    fun `speech that is not the phrase is dropped and never kept or sent`() {
        val s = Script(rose, spoken = true)
        s.say(1_000, 3_000, "so I told him the delivery was running behind")
        s.say(4_000, 5_000, "hey Rose what's the weather")  // addressed to her, but not a message
        s.say(6_000, 7_000, "hey Otto message call mum")   // another bot's name
        s.say(8_000, 9_000, "she sent a message to Rose")  // the words, not the phrase
        assertEquals(RecorderPhase.Armed, s.status.phase)
        assertEquals("", s.status.text)
        assertTrue(s.sent.isEmpty())
    }

    @Test
    fun `the phrase does nothing when the spoken trigger is off, and the microphone stays shut`() {
        val s = Script(rose, spoken = false)
        assertEquals(RecorderPhase.Idle, s.status.phase)
        assertEquals(0, s.micOpened)
        s.say(1_000, 3_000, "hey Rose, message: hello")
        assertEquals(RecorderPhase.Idle, s.status.phase)
        assertTrue(s.sent.isEmpty())
    }

    @Test
    fun `switching the spoken trigger on and off opens and closes the microphone`() {
        val s = Script(rose, spoken = false)
        s.at(1_000) { VoiceMessageEvent.SpokenTriggerChanged(it, true) }
        assertEquals(RecorderPhase.Armed, s.status.phase)
        assertEquals(1, s.micOpened)
        s.at(2_000) { VoiceMessageEvent.SpokenTriggerChanged(it, false) }
        assertEquals(RecorderPhase.Idle, s.status.phase)
        assertEquals(1, s.micClosed)
    }

    @Test
    fun `a conversation with a bot whose name is two words answers to both`() {
        val inc = CallBot("burooj-inc", "Burooj Inc")
        val s = Script(inc, spoken = true)
        s.say(1_000, 3_000, "Hey Burooj Inc message: file the quarterly return")
        assertEquals("file the quarterly return", s.status.text)
    }

    // Cutting it short -------------------------------------------------------------------------

    @Test
    fun `cancel throws the recording away`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_000, "never mind this")
        s.at(2_500) { VoiceMessageEvent.CancelRequested(it) }
        assertTrue(s.sent.isEmpty() && s.drafts.isEmpty())
        assertEquals(RecorderPhase.Idle, s.status.phase)
        assertEquals("", s.status.text)
    }

    @Test
    fun `leaving the conversation keeps the words as a draft rather than sending or losing them`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_000, "the code is four four one")
        s.at(2_500) { VoiceMessageEvent.Closed(it) }
        assertTrue(s.sent.isEmpty())
        assertEquals(listOf(VoiceMessageAction.KeepAsDraft(rose, "the code is four four one")), s.drafts)
        assertEquals(1, s.micClosed)
        assertEquals(RecorderPhase.Idle, s.status.phase)
    }

    @Test
    fun `a phone call or a dead microphone mid-recording keeps the words as a draft`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(500, 2_000, "the code is four four one")
        s.at(2_500) { VoiceMessageEvent.MicStopped(it) }
        assertTrue(s.sent.isEmpty())
        assertEquals(listOf(VoiceMessageAction.KeepAsDraft(rose, "the code is four four one")), s.drafts)
    }

    @Test
    fun `a recording nobody is speaking into ends itself as a draft and is never sent unasked`() {
        val s = Script(rose, spoken = true)
        s.say(1_000, 3_000, "hey rose message the van is outside")
        s.at(3_400 + VoiceMessageRecorder.IDLE_MS + 1) { VoiceMessageEvent.Tick(it) }
        assertTrue(s.sent.isEmpty())
        assertEquals(listOf(VoiceMessageAction.KeepAsDraft(rose, "the van is outside")), s.drafts)
        assertEquals(RecorderPhase.Armed, s.status.phase)
    }

    @Test
    fun `speaking after the first idle check does not stop the recording ending when it goes quiet`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.at(60) { VoiceMessageEvent.ControlReleased(it) }
        s.say(30_000, 32_000, "some of it")
        // The check scheduled when it began finds him active 28 s ago: nothing ends, and the next check is asked for.
        s.at(VoiceMessageRecorder.IDLE_MS) { VoiceMessageEvent.Tick(it) }
        assertEquals(RecorderPhase.Recording, s.status.phase)
        val next = s.actions.filterIsInstance<VoiceMessageAction.ScheduleTick>().last()
        assertEquals(32_400 + VoiceMessageRecorder.IDLE_MS, next.at)
        s.at(next.at) { VoiceMessageEvent.Tick(it) }
        assertTrue(s.sent.isEmpty())
        assertEquals(listOf(VoiceMessageAction.KeepAsDraft(rose, "some of it")), s.drafts)
        assertEquals(RecorderPhase.Idle, s.status.phase)
    }

    @Test
    fun `a press that never gets its release does not wedge the recorder`() {
        val s = Script(rose)
        // The control's gesture was cancelled mid-press (a recomposition), so the release never came.
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.say(500, 2_000, "half of it")
        s.at(VoiceMessageRecorder.IDLE_MS + 2_400) { VoiceMessageEvent.Tick(it) }
        assertTrue("never sent unasked", s.sent.isEmpty())
        assertEquals(listOf(VoiceMessageAction.KeepAsDraft(rose, "half of it")), s.drafts)
        assertEquals(RecorderPhase.Idle, s.status.phase)
    }

    @Test
    fun `a finger held down through the minute is still a hold in progress, and a tap afterwards still stops it`() {
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.say(500, 2_000, "going on")
        s.at(10_000) { VoiceMessageEvent.Tick(it) }
        assertEquals(RecorderPhase.Recording, s.status.phase)
        s.at(11_000) { VoiceMessageEvent.ControlReleased(it) }
        assertEquals(listOf(VoiceMessageAction.Send(rose, "going on")), s.sent)
    }

    // Order ------------------------------------------------------------------------------------

    @Test
    fun `two messages in a row are two sends, in the order they were recorded`() {
        val s = Script(rose, spoken = true)
        s.say(1_000, 2_000, "hey rose message first one")
        s.say(2_500, 3_200, "send now")
        s.say(5_000, 6_000, "hey rose message second one")
        s.say(6_500, 7_200, "send now")
        assertEquals(
            listOf("first one", "second one"),
            s.sent.map { it.text },
        )
    }

    @Test
    fun `a recording sent while the bot is busy does not wait for the bot`() {
        // The recorder knows nothing of the bot's state: a send is a send. The queue is the outbox's.
        val s = Script(rose)
        s.at(0) { VoiceMessageEvent.ControlPressed(it) }
        s.say(100, 900, "are you free after lunch")
        s.at(1_500) { VoiceMessageEvent.ControlReleased(it) }
        assertEquals(1, s.sent.size)
    }
}
