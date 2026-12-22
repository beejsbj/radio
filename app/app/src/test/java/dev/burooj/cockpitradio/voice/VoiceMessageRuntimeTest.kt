package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.Keyword
import dev.burooj.cockpitradio.call.RecorderPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-224: the runtime that wires the recorder to a microphone. The microphone here is a stand-in that says
 * what the real recogniser would; what is checked is what Burooj and the bot could observe: what is sent,
 * what comes back to the composer as a draft, and whether the microphone is on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceMessageRuntimeTest {
    private val rose = CallBot("rose", "Rose")

    private class FakeMic(private val listener: MicListener, private val models: Boolean, private val gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null) : MessageMic {
        var open = false
        var released = false
        var opens = 0
        var prepares = 0
        override suspend fun prepare(): Boolean {
            prepares++
            gate?.await()
            if (!models) listener.onNeedsDownload(150_000_000, mobile = true)
            return models
        }
        override fun open(): Boolean { open = true; opens++; return true }
        override fun close() { open = false }
        override fun release() { open = false; released = true }
        /** The microphone finishing its opening after the recorder gave up on it: on, with nothing in the recorder that would close it. */
        fun openedLate() { open = true }
        val say get() = listener
    }

    private class Rig(scope: TestScope, models: Boolean = true, gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null) {
        val sent = mutableListOf<Pair<String, String>>()
        val drafts = mutableListOf<Pair<String, String>>()
        lateinit var mic: FakeMic
        var made = 0
        val runtime = VoiceMessageRuntime(
            scope = scope.backgroundScope,
            clock = { scope.testScheduler.currentTime },
            newMic = { FakeMic(it, models, gate).also { m -> mic = m; made++ } },
            onSend = { bot, text -> sent += bot.id to text },
            onDraft = { bot, text -> drafts += bot.id to text },
        )
    }

    private fun TestScope.rig(models: Boolean = true) = Rig(this, models)

    @Test fun `tap to start, say it, tap to stop, and the transcript is sent to the bot, and the microphone goes off`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(80); rig.runtime.released(); runCurrent()
        assertTrue("the microphone is on", rig.mic.open)
        assertEquals(RecorderPhase.Recording, rig.runtime.ui.value.status.phase)

        advanceTimeBy(500); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(2_000); rig.mic.say.onSegment(500, 2_500, "remind me about the dentist"); runCurrent()
        assertEquals("the words show as he talks", "remind me about the dentist", rig.runtime.ui.value.status.text)
        assertTrue(rig.sent.isEmpty())

        advanceTimeBy(300); rig.runtime.pressed(); advanceTimeBy(60); rig.runtime.released(); runCurrent()
        assertEquals(listOf("rose" to "remind me about the dentist"), rig.sent)
        assertFalse("the microphone is off", rig.mic.open)
        assertEquals(RecorderPhase.Idle, rig.runtime.ui.value.status.phase)
        assertTrue(rig.drafts.isEmpty())
    }

    @Test fun `hold to talk, and letting go sends`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_500); rig.mic.say.onSegment(300, 1_800, "call the plumber"); runCurrent()
        advanceTimeBy(200); rig.runtime.released(); runCurrent()
        assertEquals(listOf("rose" to "call the plumber"), rig.sent)
        assertFalse(rig.mic.open)
    }

    @Test fun `saying send now ends it and sends without the phrase`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_500); rig.mic.say.onSegment(300, 1_800, "order more coffee"); runCurrent()
        advanceTimeBy(300); rig.mic.say.onKeyword(testScheduler.currentTime, Keyword.SendNow); runCurrent()
        assertEquals(listOf("rose" to "order more coffee"), rig.sent)
    }

    @Test fun `leaving the screen mid-recording keeps the words as a draft, sends nothing, and frees the microphone`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_000); rig.mic.say.onSegment(300, 1_300, "half a thought"); runCurrent()

        rig.runtime.closed(); runCurrent()
        assertTrue("never sent unasked", rig.sent.isEmpty())
        assertEquals(listOf("rose" to "half a thought"), rig.drafts)
        assertTrue("the recogniser and microphone are freed", rig.mic.released && !rig.mic.open)
        assertEquals("nothing is left on the screen's state", "", rig.runtime.ui.value.status.text)
    }

    @Test fun `a phone call taking the microphone keeps the words as a draft`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_000); rig.mic.say.onSegment(300, 1_300, "the code is four two"); runCurrent()
        rig.mic.say.onInterrupted(); runCurrent()
        assertTrue(rig.sent.isEmpty())
        assertEquals(listOf("rose" to "the code is four two"), rig.drafts)
        assertEquals(RecorderPhase.Idle, rig.runtime.ui.value.status.phase)
    }

    @Test fun `with no speech models the control says so and records nothing`() = runTest {
        val rig = rig(models = false)
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        assertEquals(RecorderPhase.Idle, rig.runtime.ui.value.status.phase)
        assertNotNull(rig.runtime.ui.value.notice)
        assertTrue(rig.runtime.ui.value.notice!!.contains("150 MB"))
        assertTrue(rig.sent.isEmpty() && rig.drafts.isEmpty())
        assertEquals(0, rig.mic.opens)
        rig.runtime.dismissNotice()
        assertNull(rig.runtime.ui.value.notice)
    }

    @Test fun `a minute of silence after he began turns it into a draft instead of sending`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_000); rig.mic.say.onSegment(300, 1_300, "and then I forgot"); runCurrent()
        advanceTimeBy(61_000); runCurrent()
        assertTrue(rig.sent.isEmpty())
        assertEquals(listOf("rose" to "and then I forgot"), rig.drafts)
        assertFalse(rig.mic.open)
    }

    @Test fun `with the spoken trigger on, only Hey Rose message starts a message and everything else is dropped`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        assertTrue("listening for the phrase", rig.mic.open)
        assertEquals(RecorderPhase.Armed, rig.runtime.ui.value.status.phase)

        advanceTimeBy(500); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_000); rig.mic.say.onSegment(500, 1_500, "what time is the football on"); runCurrent()
        assertEquals("table talk is not kept", "", rig.runtime.ui.value.status.text)
        assertEquals(RecorderPhase.Armed, rig.runtime.ui.value.status.phase)

        advanceTimeBy(3_000); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(2_000); rig.mic.say.onSegment(4_500, 6_500, "Hey Rose, message: buy oat milk send now"); runCurrent()
        assertEquals(listOf("rose" to "buy oat milk"), rig.sent)
        assertTrue("and it goes back to listening for the phrase", rig.mic.open)
        assertEquals(RecorderPhase.Armed, rig.runtime.ui.value.status.phase)
        assertTrue(rig.drafts.isEmpty())

        rig.runtime.closed(); runCurrent()
        assertTrue(rig.mic.released)
        assertTrue("the table talk was never kept anywhere", rig.drafts.isEmpty())
    }

    @Test fun `leaving the screen while the models load never turns the microphone on`() = runTest {
        val loading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rig = Rig(this, gate = loading)
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        assertTrue("it is getting ready", rig.runtime.ui.value.preparing)

        rig.runtime.closed(); runCurrent()
        loading.complete(Unit); runCurrent()

        assertEquals("the microphone was never opened for a screen that had gone", 0, rig.mic.opens)
        assertFalse(rig.mic.open)
        assertTrue(rig.mic.released)
        assertTrue(rig.sent.isEmpty() && rig.drafts.isEmpty())
    }

    @Test fun `pausing the screen turns the microphone off but keeps the speech models loaded`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        assertTrue("listening for the phrase", rig.mic.open)

        rig.runtime.paused(); runCurrent()
        assertFalse("the microphone is off the moment the screen pauses", rig.mic.open)
        assertFalse("but the recogniser is not freed: the models stay loaded", rig.mic.released)
        assertEquals(1, rig.mic.prepares)
    }

    @Test fun `resuming after a pause turns the microphone on again without loading the models a second time`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        rig.runtime.paused(); runCurrent()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()

        assertTrue("listening again", rig.mic.open)
        assertEquals("one recogniser, made once", 1, rig.made)
        assertEquals("the models were loaded exactly once across the pause", 1, rig.mic.prepares)
        assertEquals(2, rig.mic.opens)
    }

    @Test fun `stopping after a pause frees the recogniser, and the next visit loads the models afresh`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        rig.runtime.paused(); runCurrent()
        rig.runtime.closed(); runCurrent()
        assertTrue("stopped: the recogniser and microphone are freed", rig.mic.released && !rig.mic.open)

        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        assertEquals("a new recogniser for the new visit", 2, rig.made)
        assertEquals(1, rig.mic.prepares)
        assertTrue(rig.mic.open)
    }

    @Test fun `a recording in progress when the screen pauses is kept as a draft, and the microphone is off`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = false); runCurrent()
        rig.runtime.pressed(); advanceTimeBy(50); rig.runtime.released(); runCurrent()
        advanceTimeBy(300); rig.mic.say.onSpeechStarted(testScheduler.currentTime); runCurrent()
        advanceTimeBy(1_000); rig.mic.say.onSegment(300, 1_300, "half a thought"); runCurrent()

        rig.runtime.paused(); runCurrent()
        assertTrue("never sent unasked", rig.sent.isEmpty())
        assertEquals(listOf("rose" to "half a thought"), rig.drafts)
        assertFalse(rig.mic.open)
        assertFalse("the models stay loaded", rig.mic.released)
    }

    @Test fun `pausing while the models load never turns the microphone on, and resuming turns it on without loading them again`() = runTest {
        val loading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rig = Rig(this, gate = loading)
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        rig.runtime.paused(); runCurrent()
        loading.complete(Unit); runCurrent()
        assertEquals("never opened for a screen that had paused", 0, rig.mic.opens)
        assertFalse(rig.mic.released)

        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        assertEquals(1, rig.mic.opens)
        assertEquals(1, rig.mic.prepares)
    }

    // PR #47 review (Haiku 1): the microphone is off after a pause whatever the recorder believes. Normally the recorder's
    // own CloseMic does it; this is the case where it doesn't know the microphone is on (it opened after the recorder had
    // already stopped listening for the phrase), so only the runtime's own close on pause can switch it off.
    @Test fun `pausing turns the microphone off even when the recorder believes it is already off`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        rig.runtime.spokenTriggerChanged(false); runCurrent()
        assertFalse("the recorder closed it", rig.mic.open)
        rig.mic.openedLate()
        assertTrue(rig.mic.open)

        rig.runtime.paused(); runCurrent()
        assertFalse("off, though the recorder had nothing to close", rig.mic.open)
        assertFalse("and the models stay loaded", rig.mic.released)
    }

    @Test fun `a paused screen gives the models up when asked to trim memory, and a screen in front does not`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        rig.runtime.trimmed(); runCurrent()
        assertFalse("in front: the models stay", rig.mic.released)
        assertTrue(rig.mic.open)

        rig.runtime.paused(); runCurrent()
        rig.runtime.trimmed(); runCurrent()
        assertTrue("paused: freed", rig.mic.released && !rig.mic.open)

        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        assertEquals("the next visit loads afresh", 2, rig.made)
        assertTrue(rig.mic.open)
    }

    // T-281 (PR #47 review, Haiku M2): the phone asks for memory while the screen is paused, and the screen is back in front
    // before the queue reaches the trim. By then the models are in use again, so the trim must leave them.
    @Test fun `a trim asked for while paused leaves the models once the screen is back before it is handled`() = runTest {
        val rig = rig()
        rig.runtime.opened(rose, spokenTrigger = true); runCurrent()
        val first = rig.mic

        rig.runtime.paused()
        rig.runtime.trimmed()
        rig.runtime.opened(rose, spokenTrigger = true)
        runCurrent()

        assertFalse("back in front before the trim was handled: the models stay", first.released)
        assertEquals("one recogniser, made once", 1, rig.made)
        assertEquals("the models were loaded once", 1, first.prepares)
        assertTrue("listening again", first.open)
    }
}
