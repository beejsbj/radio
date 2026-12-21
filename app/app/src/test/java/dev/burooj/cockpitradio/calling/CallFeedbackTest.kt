package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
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
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.HeardCue
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.FeltOffMark
import dev.burooj.cockpitradio.call.PlaybackState
import dev.burooj.cockpitradio.call.RunEvent
import dev.burooj.cockpitradio.call.Stalls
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
import kotlinx.serialization.json.Json

/**
 * T-214: what a call sends the feedback intake. The call engine decides (its timelines are in
 * `:call`); here its actions become the contract's records, with the call's settings and voice engine.
 */
class CallFeedbackTest {
    @get:org.junit.Rule val folder = org.junit.rules.TemporaryFolder()

    private fun sender(backend: Backend, scope: kotlinx.coroutines.test.TestScope,
                       retryAfterMs: List<Long> = listOf(1_000), log: (String) -> Unit = {}) =
        FeedbackOutbox(folder.newFolder(), backend, scope, clock = { start + scope.testScheduler.currentTime },
            retryAfterMs = retryAfterMs, io = kotlin.coroutines.EmptyCoroutineContext, log = log)

    private val otto = CallBot("otto", "Otto", "af_heart")
    private val start = 1_797_800_000_000L // 2026-12-20T20:53:20Z: call time 0
    private fun feedback(engine: VoiceEngine = VoiceEngine.Supertonic) =
        CallFeedback("c_test", engine, start, newRecordId = { "fb_test_0001" })

    /** Plays [events] through a real engine and returns its actions. */
    private fun play(vararg events: CallEvent): List<CallAction> {
        val engine = CallEngine("c_test")
        return (events.toList() + CallEvent.Tick(events.last().at + 2_001)).flatMap { engine.handle(it) }
    }

    @Test
    fun `the spoken marker reaches the intake with the call's settings, its voice engine and no words`() = runTest {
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

        sender(fake, this).enqueue(feedback().marker(mark))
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
        assertTrue(sent.transcript.isEmpty())
        for (shape in listOf(sent, sent.copy(about = null))) {
            val json = FeedbackCodec.encode(shape)
            assertTrue(json.contains("\"transcript\":[]"))
            assertFalse(json.contains("weather") || json.contains("Sunny") || json.contains("felt off") || json.contains("audio"))
        }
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
            record.turns.map { it.copy(waits = null) },
        )
        // T-310: what wasn't observed is missing, with its cause; nothing is made up.
        assertEquals(null, record.turns[0].waits!!.stalls)
        assertEquals("not_reported", record.turns[0].waits!!.missing["stalls"])
        assertEquals("no_answer", record.turns[1].waits!!.missing["answer"])
    }

    // T-310 criterion 3: one controlled delayed reply through the app, as the shared fixture.
    @Test
    fun `a delayed reply's wait, cues, progress and stall reach the intake as the contract's record`() = runTest {
        val callId = "c_0a1b2c3d4e5f"
        val turn1 = "$callId-turn-1"
        val turn2 = "$callId-turn-2"
        val engine = CallEngine(callId)
        // Call time 30.25 s is 2026-12-13T21:04:00.250Z, when the call ends.
        val feel = CallFeedback(callId, VoiceEngine.Kokoro, 1_797_195_810_000L, newRecordId = { "fb_time_0001" })
        val bluetoothLocked = PlaybackPlace("bluetooth", true)
        val settings = CallSettings(handsFree = true)
        val actions = listOf(
            CallEvent.CallStarted(0, otto, CallMode.Direct, settings),
            CallEvent.SpeechStarted(1_000),
            CallEvent.TurnModelVerdict(2_400, pausedAt = 2_000, complete = true),
            CallEvent.SpeechSegment(2_550, 1_000, 2_000, "what's the weather in Lisbon"),
            CallEvent.CueSounding(2_590, true, "Heard you."),
            CallEvent.Run(2_630, RunEvent.TurnStarted("otto", "t1", turn1)),
            CallEvent.CueSounding(3_490, false, "Heard you."),
            // Spoken progress: the bot starts a tool.
            CallEvent.Run(4_000, RunEvent.Tool("otto", "t1", "web_search", finished = false)),
            CallEvent.CueSounding(4_040, true, "Working on it."),
            // The answer comes six seconds after the turn went.
            CallEvent.Run(8_550, RunEvent.BotMessage("otto", "t1", "m1", "Eighteen degrees and sunny.", complete = true)),
            CallEvent.Run(8_570, RunEvent.TurnCompleted("otto", "t1", null, "success")),
            CallEvent.CueSounding(8_610, true, "Done."),
            CallEvent.Playback(8_870, "$callId-say-1", PlaybackState.Started),
            // It ran dry once, for 1.5 s, while it played.
            CallEvent.Playback(13_870, "$callId-say-1", PlaybackState.Finished, Stalls(1, 1_500)),
            // A second turn the bot never answers.
            CallEvent.SpeechStarted(15_000),
            CallEvent.TurnModelVerdict(16_400, pausedAt = 16_000, complete = true),
            CallEvent.SpeechSegment(16_550, 15_000, 16_000, "and tomorrow"),
            CallEvent.CueSounding(16_590, true, "Heard you."),
            CallEvent.Run(16_630, RunEvent.TurnStarted("otto", "t2", turn2)),
            CallEvent.Run(19_630, RunEvent.TurnCompleted("otto", "t2", null, "failure")),
            CallEvent.EndRequested(30_250),
        ).flatMap { engine.handle(it) }
        actions.filterIsInstance<CallAction.RecordTiming>().forEach { feel.timing(it.timing, bluetoothLocked) }
        val fake = FakeBackend(Fixtures.read("bots.json"), null)

        sender(fake, this).enqueue(feel.timings("otto", settings, 30_250)!!)
        advanceUntilIdle()

        val sent = fake.feedback.single()
        assertEquals(Json.parseToJsonElement(Fixtures.read("feedback-timings.json")), Json.parseToJsonElement(FeedbackCodec.encode(sent)))
    }

    @Test
    fun `a mark says which turn it is about, whether Burooj was waiting, the mode and where the audio went`() {
        val actions = play(
            CallEvent.CallStarted(0, otto, CallMode.Direct, CallSettings(handsFree = true)),
            CallEvent.SpeechStarted(1_000),
            CallEvent.TurnModelVerdict(2_400, pausedAt = 2_000, complete = true),
            CallEvent.SpeechSegment(2_550, 1_000, 2_000, "what's the weather"),
            CallEvent.Run(3_000, RunEvent.TurnStarted("otto", "t1", "c_test-turn-1")),
            CallEvent.SpeechStarted(5_000),
            CallEvent.SpeechSegment(6_550, 5_000, 6_000, "Radio, that felt off"),
        )
        val mark = actions.filterIsInstance<CallAction.MarkFeltOff>().single().mark

        val record = feedback().marker(mark, PlaybackPlace("speaker", false))

        assertEquals(FeedbackRecord.Marker.About("c_test-turn-1", "waiting", "direct", "speaker", false), record.about)
    }

    @Test
    fun `an intake from before T-310 refuses the new fields, and the record is kept in the T-214 shape`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        val tried = mutableListOf<FeedbackRecord>()
        // As the plugin before T-310 answers: 400 for any field the contract didn't name then.
        val oldIntake = object : Backend by fake {
            override suspend fun sendFeedback(record: FeedbackRecord) {
                tried += record
                if (FeedbackCodec.encode(record).contains("\"missing\"")) throw BackendException.Http(400, "a turn has fields the contract doesn't name")
                fake.sendFeedback(record)
            }
        }
        val feel = feedback().apply { timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, TimingOutcome.Spoken)) }
        val logged = mutableListOf<String>()

        sender(oldIntake, this, log = { logged += it }).enqueue(feel.timings("otto", CallSettings(), 9_000)!!)
        advanceUntilIdle()

        assertEquals("tried once as T-310, once as T-214", 2, tried.size)
        val kept = fake.feedback.single() as FeedbackRecord.Timings
        assertEquals(null, kept.turns.single().waits)
        assertEquals(2_070L, kept.turns.single().firstAudioMs)
        assertTrue(logged.any { "sending it without them" in it })
    }

    // T-351 (Codex on #43): the record sent again in the T-214 shape was dropped at its first failure, even one
    // the sender tries again for any other record.
    @Test
    fun `a record sent again in the T-214 shape is tried again while bjslab can't be reached`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        var t214Tries = 0
        val oldIntake = object : Backend by fake {
            override suspend fun sendFeedback(record: FeedbackRecord) {
                if (FeedbackCodec.encode(record).contains("\"missing\"")) throw BackendException.Http(400, "a turn has fields the contract doesn't name")
                if (++t214Tries == 1) throw BackendException.Unreachable(java.io.IOException("no route to bjslab"))
                fake.sendFeedback(record)
            }
        }
        val feel = feedback().apply { timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, TimingOutcome.Spoken)) }

        sender(oldIntake, this, retryAfterMs = listOf(1_000, 1_000)).enqueue(feel.timings("otto", CallSettings(), 9_000)!!)
        advanceUntilIdle()

        assertEquals("the T-214 shape was tried again after the failure", 2, t214Tries)
        val kept = fake.feedback.single() as FeedbackRecord.Timings
        assertEquals(null, kept.turns.single().waits)
    }

    @Test
    fun `a T-214 shaped refusal is not tried again in that shape`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        var tries = 0
        val refuses = object : Backend by fake {
            override suspend fun sendFeedback(record: FeedbackRecord) {
                tries++
                throw BackendException.Http(400, "bad")
            }
        }
        sender(refuses, this).enqueue(tapRecord(feedback().ended("otto", "Otto", CallSettings(), 1, true)!!, true, start))
        advanceUntilIdle()

        assertEquals("a record with nothing of T-310's is refused once, as before", 1, tries)
    }

    @Test
    fun `a refusal of a T-310 value is not hidden by sending the record sending it without them`() = runTest {
        val fake = FakeBackend(Fixtures.read("bots.json"), null)
        var tries = 0
        val strict = object : Backend by fake {
            override suspend fun sendFeedback(record: FeedbackRecord) {
                tries++
                throw BackendException.Http(400, "turns[0].stall_ms must be a whole number of milliseconds, 0 or more.")
            }
        }
        val feel = feedback().apply { timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, TimingOutcome.Spoken)) }
        val logged = mutableListOf<String>()

        sender(strict, this, log = { logged += it }).enqueue(feel.timings("otto", CallSettings(), 9_000)!!)
        advanceUntilIdle()

        assertEquals("refused once, not stripped and sent again", 1, tries)
        assertTrue(logged.any { "was not kept" in it })
    }

    @Test
    fun `a turn's cues are cut to what the intake takes, the first ones kept`() {
        val cues = (0 until 40).map { HeardCue(if (it == 0) Cue.HeardYou else Cue.Working, askedAt = 2_550L + it * 1_000, soundedAt = 2_590L + it * 1_000) }
        val feel = feedback().apply {
            timing(TurnTiming("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 60_000, TimingOutcome.Spoken, cues = cues))
        }

        val sent = feel.timings("otto", CallSettings(), 90_000)!!.turns.single().waits!!.cues

        assertEquals(32, sent.size)
        assertEquals("heard_you", sent.first().cue)
        assertEquals(2_590L, sent.first().soundedAtMs)
    }

    @Test
    fun `every cue has its own snake_case name for the contract, "Who was that for" included`() {
        val names = Cue.entries.map { CallFeedback.cueName(it) }
        assertEquals("who_for", CallFeedback.cueName(Cue.WhoFor))
        assertEquals("repeat_request", CallFeedback.cueName(Cue.RepeatRequest))
        assertEquals("delivery_uncertain", CallFeedback.cueName(Cue.DeliveryUncertain))
        assertEquals(Cue.entries.size, names.toSet().size)
        names.forEach { assertTrue(it, it.matches(Regex("[a-z]+(_[a-z]+)*"))) }
    }

    @Test
    fun `the route is named for the contract`() {
        assertEquals("bluetooth", routeName(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals("bluetooth", routeName(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals("speaker", routeName(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals("earpiece", routeName(android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertEquals("wired", routeName(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals("other", routeName(android.media.AudioDeviceInfo.TYPE_HDMI))
        assertNull("no device, no route: not a guess", routeName(null))
    }

    @Test
    fun `a marker is cut to what the intake takes, and a long unbroken run is shortened, not refused`() {
        val link = "https://example.com/" + "a".repeat(300)
        val lines = (1..80).map { TranscriptLine(it * 100L, Speaker.Burooj, "line $it") } +
            TranscriptLine(9_000, Speaker.Bot("otto"), "see $link and " + "word ".repeat(600))
        val record = feedback().run { withWords(marker(FeltOffMark(9_500, "otto", CallSettings())), lines) }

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
        val record = feedback().run { withWords(marker(FeltOffMark(9_500, "otto", CallSettings())), lines) }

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
        val record = feedback().run { withWords(marker(FeltOffMark(9_500, "otto", CallSettings())), lines) }

        assertTrue("encodes to ${bytes(record)} bytes", bytes(record) <= 64 * 1024)
        assertEquals("the reply that was playing", record.transcript.first().text)
        assertEquals(8_000L, record.transcript.last().atMs)
    }

    @Test
    fun `a marker over 60 lines keeps the reply that was playing too`() {
        val reply = TranscriptLine(0, Speaker.Bot("otto"), "the reply that was playing")
        val lines = listOf(reply) + (1..70).map { TranscriptLine(it * 100L, Speaker.Burooj, "line $it") }
        val record = feedback().run { withWords(marker(FeltOffMark(9_500, "otto", CallSettings())), lines) }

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
        val sender = sender(fake, this, retryAfterMs = listOf(1_000, 1_000))
        val record = tapRecord(feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!, true, start)

        sender.enqueue(record)
        advanceTimeBy(1_500)
        assertTrue(fake.feedback.isEmpty())
        fake.reachable = true
        advanceUntilIdle()
        sender.enqueue(record)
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
        sender(refusing, this, log = { logged += it }).enqueue(tapRecord(feedback().ended("otto", "Otto", CallSettings(), 8_000, streamOpened = true)!!, true, start))
        advanceUntilIdle()

        assertEquals("not retried", 1, refusing.tries)
        assertEquals(listOf("feedback: the tap record was not kept (the backend refused it)"), logged)
    }
}
