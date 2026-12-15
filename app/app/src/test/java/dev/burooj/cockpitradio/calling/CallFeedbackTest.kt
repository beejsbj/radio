package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.FeltOffMark
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TimingOutcome
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.call.TurnTiming
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-214: what a call sends the feedback intake. The call engine decides (its timelines are in
 * `:call`); here its actions become the contract's records, with the call's settings and voice engine.
 */
class CallFeedbackTest {
    private val otto = CallBot("otto", "Otto", "af_heart")
    private val start = 1_797_800_000_000L // 2026-12-20T20:53:20Z: call time 0
    private fun feedback(engine: VoiceEngine = VoiceEngine.Supertonic) =
        CallFeedback("c_test", engine, start, newRecordId = { "fb_test_0001" })

    /** Plays [events] through a real engine and returns its actions. */
    private fun play(vararg events: CallEvent): List<CallAction> {
        val engine = CallEngine("c_test")
        return events.flatMap { engine.handle(it) }
    }

    @Test
    fun `the spoken marker reaches the intake with the call's settings, its voice engine and the words before it`() = runTest {
        val settings = CallSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 900)
        val actions = play(
            CallEvent.CallStarted(0, otto, CallMode.Direct, settings),
            CallEvent.SpeechStarted(1_000),
            CallEvent.SpeechSegment(2_550, 1_000, 2_000, "what's the weather"),
            CallEvent.Tick(2_900),
            CallEvent.Run(3_000, RunEvent.TurnStarted("otto", "t1", "c_test-turn-1")),
            CallEvent.Run(3_500, RunEvent.BotMessage("otto", "t1", "m1", "Sunny all day.", complete = true)),
            CallEvent.Run(3_520, RunEvent.TurnCompleted("otto", "t1", null, "success")),
            CallEvent.Playback(3_820, "c_test-say-1", PlaybackState.Started),
            CallEvent.SpeechStarted(10_000),
            CallEvent.SpeechSegment(11_750, 10_000, 11_200, "Radio, that felt off"),
        )
        val mark = actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark
        val fake = FakeBackend(Fixtures.read("bots.json"), null)

        FeedbackSender(fake, this).send(feedback().marker(mark))
        advanceUntilIdle()

        val sent = fake.feedback.single() as FeedbackRecord.Marker
        assertEquals("otto", sent.botId)
        assertEquals(11_750L, sent.atMs)
        assertEquals("2026-12-20T20:53:31.750Z", sent.at)
        assertEquals(
            mapOf("hands_free" to true, "end_of_turn" to "pause", "pause_ms" to 900L, "turn_model_max_pause_ms" to 3000L,
                "hold_on_max_ms" to 30000L, "voice_engine" to "supertonic", "barge_in" to "duck_then_judge"),
            sent.settings,
        )
        assertEquals(listOf("burooj" to "what's the weather", "bot" to "Sunny all day."), sent.transcript.map { it.speaker to it.text })
        assertEquals(listOf(null, "otto"), sent.transcript.map { it.botId })
        assertFalse("the marker phrase is not in the record", sent.transcript.any { it.text.contains("felt off") })
    }

    @Test
    fun `a call's timings become one record, each turn under the bot it went to`() {
        val feel = feedback(VoiceEngine.Kokoro)
        assertNull("no turns, no record", feel.timings("otto", CallSettings(), 9_000))
        feel.timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, TimingOutcome.Spoken))
        feel.timing(TurnTiming("c_test-turn-2", "rose", 9_200, 9_750, 10_150, null, TimingOutcome.NoAnswer))

        val record = feel.timings("rose", CallSettings(handsFree = true), 20_000)!!

        assertEquals("rose", record.botId)
        assertEquals("kokoro", record.settings["voice_engine"])
        assertEquals(
            listOf(
                FeedbackRecord.Timings.Turn("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, 550, 2_070, "spoken"),
                FeedbackRecord.Timings.Turn("c_test-turn-2", "rose", 9_200, 9_750, 10_150, null, 550, null, "no_answer"),
            ),
            record.turns,
        )
    }

    @Test
    fun `a marker is cut to what the intake takes, and a long unbroken run is shortened, not refused`() {
        val link = "https://example.com/" + "a".repeat(300)
        val lines = (1..80).map { TranscriptLine(it * 100L, Speaker.Burooj, "line $it") } +
            TranscriptLine(9_000, Speaker.Bot("otto"), "see $link and " + "word ".repeat(600))
        val record = feedback().marker(FeltOffMark(9_500, "otto", CallSettings(), lines))

        assertEquals(60, record.transcript.size)
        val last = record.transcript.last().text
        assertTrue("no line over 2,000 characters", record.transcript.all { it.text.length <= 2_000 })
        assertFalse("no run of 200 characters without a space", Regex("""\S{200,}""").containsMatchIn(last))
        assertTrue(last.startsWith("see https://example.com/"))
    }

    @Test
    fun `the tap after a call carries that call's settings`() {
        val ended = feedback(VoiceEngine.Supertonic).ended("rose", "Rose", CallSettings(handsFree = false), 30_000, streamOpened = true)!!

        val tap = tapRecord(ended, feltGood = false, atWallMs = start + 60_000, recordId = "fb_tap_test1")

        assertEquals("c_test", tap.callId)
        assertEquals("rose", tap.botId)
        assertFalse(tap.feltGood)
        assertEquals(false, tap.settings["hands_free"])
        assertEquals("supertonic", tap.settings["voice_engine"])
    }

    // PR #29 round 2: when the tap is asked for, and records that fit the intake's body cap.

    @Test
    fun `a call whose bot never answered the phone asks nothing, and one that talked does`() {
        assertNull("stream never opened, no turn sent", feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = false))
        assertEquals(start + 8_000, feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!.endedAtWallMs)
        val sentOne = feedback().apply { timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, null, TimingOutcome.CallEnded)) }
        assertTrue("a turn was sent", sentOne.ended("otto", "Otto", CallSettings(), 8_000, streamOpened = false) != null)
    }

    @Test
    fun `the tap is asked for fifteen minutes after the call, not hours later`() {
        val ended = feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!
        assertTrue(ended.asksAt(ended.endedAtWallMs + 1_000))
        assertTrue(ended.asksAt(ended.endedAtWallMs + 14 * 60_000))
        assertFalse(ended.asksAt(ended.endedAtWallMs + 15 * 60_000))
        assertFalse("the next morning", ended.asksAt(ended.endedAtWallMs + 9 * 3_600_000))
    }

    private fun bytes(record: FeedbackRecord) = FeedbackCodec.encode(record).toByteArray(Charsets.UTF_8).size

    @Test
    fun `the largest marker the app can build fits the intake's 64 KiB, keeping the newest lines`() {
        // Every line at the most characters a line takes, in the characters that encode longest.
        val heavy = "\"é\u0001😀 ".repeat(400)
        val lines = (1..80).map { TranscriptLine(it * 100L, if (it % 2 == 0) Speaker.Burooj else Speaker.Bot("o".repeat(64)), "$it $heavy") }
        val record = feedback().marker(FeltOffMark(9_500, "otto", CallSettings(), lines))

        assertTrue("encodes to ${bytes(record)} bytes", bytes(record) <= 64 * 1024)
        assertTrue("some words survive", record.transcript.isNotEmpty())
        assertEquals("the newest line is kept", 8_000L, record.transcript.last().atMs)
    }

    // T-261 4: trimming keeps the first line, the reply that was playing, and the newest ones.
    @Test
    fun `a marker trimmed to fit keeps the reply that was playing and the newest lines`() {
        val heavy = "\"é\u0001😀 ".repeat(400)
        val reply = TranscriptLine(0, Speaker.Bot("otto"), "the reply that was playing")
        val lines = listOf(reply) + (1..80).map { TranscriptLine(it * 100L, Speaker.Burooj, "$it $heavy") }
        val record = feedback().marker(FeltOffMark(9_500, "otto", CallSettings(), lines))

        assertTrue("encodes to ${bytes(record)} bytes", bytes(record) <= 64 * 1024)
        assertEquals("the reply that was playing", record.transcript.first().text)
        assertEquals(8_000L, record.transcript.last().atMs)
    }

    @Test
    fun `a marker over 60 lines keeps the reply that was playing too`() {
        val reply = TranscriptLine(0, Speaker.Bot("otto"), "the reply that was playing")
        val lines = listOf(reply) + (1..70).map { TranscriptLine(it * 100L, Speaker.Burooj, "line $it") }
        val record = feedback().marker(FeltOffMark(9_500, "otto", CallSettings(), lines))

        assertEquals(60, record.transcript.size)
        assertEquals("the reply that was playing", record.transcript.first().text)
        assertEquals("line 70", record.transcript.last().text)
    }

    @Test
    fun `the largest timings the app can build fit the intake's 64 KiB, keeping the newest turns`() {
        val feel = feedback()
        repeat(800) { n ->
            feel.timing(TurnTiming("c_" + "x".repeat(40) + "-turn-$n", "b".repeat(64), 604_000_000L, 604_000_001L,
                604_000_002L, 604_000_003L, TimingOutcome.Spoken))
        }
        val record = feel.timings("otto", CallSettings(), 604_800_000L)!!

        assertTrue("encodes to ${bytes(record)} bytes", bytes(record) <= 64 * 1024)
        assertTrue(record.turns.size in 1..500)
        assertTrue("the newest turn is kept", record.turns.last().turnId.endsWith("-turn-799"))
    }

    @Test
    fun `a record sent while bjslab can't be reached is tried again, and kept once`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        fake.reachable = false
        val sender = FeedbackSender(fake, this, retryAfterMs = listOf(1_000, 1_000))
        val record = tapRecord(feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!, true, start)

        sender.send(record)
        advanceTimeBy(1_500)
        assertTrue(fake.feedback.isEmpty())
        fake.reachable = true
        advanceUntilIdle()
        sender.send(record)
        advanceUntilIdle()

        assertEquals(listOf(record), fake.feedback)
    }

    @Test
    fun `a failure feedback can't recover from is dropped without taking the call down`() = runTest {
        val refusing = object : dev.burooj.cockpitradio.backend.Backend by FakeBackend(Fixtures.read("bots.json"), null) {
            var tries = 0
            override suspend fun sendFeedback(record: FeedbackRecord) {
                tries++
                throw BackendException.Http(415, "The feedback intake never takes audio.")
            }
        }
        val logged = mutableListOf<String>()
        FeedbackSender(refusing, this, log = { logged += it }).send(tapRecord(feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!, true, start))
        advanceUntilIdle()

        assertEquals("not retried", 1, refusing.tries)
        assertEquals(listOf("feedback: the tap record was not kept (Http)"), logged)
    }
}
