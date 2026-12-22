package dev.burooj.cockpitradio.backend

import dev.burooj.cockpitradio.backend.FeedbackQueueCodec.Stored
import org.junit.Assert.*
import org.junit.Test

/**
 * T-394: what the feedback outbox may keep at rest. Synthetic records only: made-up ids, settings and
 * words that stand for nothing anyone said.
 */
class FeedbackQueueCodecTest {
    private val at = "2026-12-20T20:53:31.750Z"
    private val settings = mapOf<String, Any?>("hands_free" to true, "end_of_turn" to "pause", "pause_ms" to 900L, "voice_engine" to "supertonic", "barge_in" to "duck_then_judge")
    private val about = FeedbackRecord.Marker.About("c_test-turn-1", "playing", "direct", "bluetooth", true)

    private fun marker(
        id: String = "fb_marker_0001",
        botId: String = "otto",
        settings: Map<String, Any?> = this.settings,
        transcript: List<FeedbackRecord.Marker.Line> = emptyList(),
        about: FeedbackRecord.Marker.About? = this.about,
    ) = FeedbackRecord.Marker(id, "c_test", botId, at, settings, 11_750L, transcript, about)

    private fun tap(feltGood: Boolean = true) = FeedbackRecord.Tap("fb_tap_0001", "c_test", "otto", at, settings, feltGood)

    private fun timings(outcome: String = "spoken", cue: String = "heard_you", missing: Map<String, String> = mapOf("stalls" to "not_reported")) =
        FeedbackRecord.Timings(
            "fb_timings_0001", "c_test", "otto", at, settings,
            listOf(
                FeedbackRecord.Timings.Turn("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, 550, 2_070, outcome),
                FeedbackRecord.Timings.Turn(
                    "c_test-turn-2", "otto", null, 9_750, 10_150, null, null, null, "no_answer",
                    FeedbackRecord.Timings.Waits(
                        botStartedAtMs = 10_200, botDoneAtMs = null, speakAtMs = null, waitFrom = "turn_end",
                        cues = listOf(FeedbackRecord.Timings.Cue(cue, 10_160, 10_200), FeedbackRecord.Timings.Cue("working", 11_000, null)),
                        playbackEndedAtMs = null, playbackEnd = "stopped", stalls = 2, stallMs = 1_500, route = "hearing_aid", locked = false,
                        missing = missing,
                    ),
                ),
            ),
        )

    @Test fun `a tap, a marker and timings come back from storage exactly as they went in`() {
        for (record in listOf(tap(true), tap(false), marker(), marker(about = null), timings())) {
            val stored = FeedbackQueueCodec.encode(Stored.Pending(record, 1_000L, legacyShape = false))
            val back = FeedbackQueueCodec.decode(stored) as Stored.Pending
            assertEquals(record, back.record)
            assertEquals(1_000L, back.queuedAtMs)
            assertEquals("the same record is sent whether or not the process restarted", FeedbackCodec.encode(record), FeedbackCodec.encode(back.record))
        }
    }

    @Test fun aPendingLiveMarkKeepsTheHermesBotAndNoWordsAcrossAnUpgrade() {
        val mark = marker(botId = "hermes", about = about.copy(mode = "live"))
        for (legacy in listOf(true, false)) {
            val pending = Stored.Pending(mark, 1_000L, legacy)
            val disk = FeedbackQueueCodec.encode(pending)
            assertFalse(disk.contains("transcript"))
            assertEquals(pending, FeedbackQueueCodec.decode(disk))
        }
    }

    @Test fun directCuesSurviveRestartWithoutOpeningTheQueueToFreeText() {
        val direct = settings + mapOf("admission" to "isolated", "without_judge" to "name_while_busy")
        for (name in listOf("who_for", "repeat_request", "delivery_uncertain")) {
            val record = timings(cue = name).copy(settings = direct)
            assertEquals(record, FeedbackQueueCodec.accept(record))
            val disk = FeedbackQueueCodec.encode(Stored.Pending(record, 1_000L, false))
            assertEquals(record, (FeedbackQueueCodec.decode(disk) as Stored.Pending).record)
        }
        assertNull(FeedbackQueueCodec.accept(timings(cue = "another_name")))
    }

    @Test fun `a stored marker has no transcript key at all`() {
        val stored = FeedbackQueueCodec.encode(Stored.Pending(marker(), 1_000L, false))
        assertFalse(stored, stored.contains("transcript"))
        assertFalse(stored, stored.contains("\"text\""))
    }

    @Test fun `a marker with any transcript line is refused, however short`() {
        val line = FeedbackRecord.Marker.Line(1_000, "burooj", null, "synthetic words")
        assertNull(FeedbackQueueCodec.accept(marker(transcript = listOf(line))))
        assertNotNull(FeedbackQueueCodec.accept(marker(transcript = emptyList())))
    }

    @Test fun `a stored entry that carries a transcript is not read back`() {
        val wire = FeedbackCodec.encode(marker(transcript = listOf(FeedbackRecord.Marker.Line(1_000, "burooj", null, "synthetic words"))))
        val entry = """{"v":1,"state":"pending","queued_at":5,"legacy":false,"record":$wire}"""
        assertNull(FeedbackQueueCodec.decode(entry))
    }

    @Test fun `fields are ids, numbers, times and the contract's names, never free text`() {
        assertNotNull(FeedbackQueueCodec.accept(marker(botId = "a".repeat(128))))
        assertNull(FeedbackQueueCodec.accept(marker(botId = "a".repeat(129))))
        assertNull("a bot id with spaces", FeedbackQueueCodec.accept(marker(botId = "otto says hello")))
        assertNull("a record id that could climb out of the directory", FeedbackQueueCodec.accept(marker(id = "../fb_marker")))
        assertNull("a record id with a dot", FeedbackQueueCodec.accept(marker(id = "fb.marker")))
        assertNull("a setting that is a sentence", FeedbackQueueCodec.accept(marker(settings = settings + ("end_of_turn" to "a whole sentence of words"))))
        assertNull("a setting name that is not a name", FeedbackQueueCodec.accept(marker(settings = settings + ("Some Words" to true))))
        assertNull("a setting that is not plain", FeedbackQueueCodec.accept(marker(settings = settings + ("list" to listOf(1, 2)))))
        assertNull("too many settings", FeedbackQueueCodec.accept(marker(settings = (1..40).associate { "s$it" to true })))
        assertNull("when it was said, in words", FeedbackQueueCodec.accept(marker().copy(at = "yesterday evening")))
        assertNull("during, in words", FeedbackQueueCodec.accept(marker(about = about.copy(during = "while he was saying thanks"))))
        assertNull("a route in words", FeedbackQueueCodec.accept(marker(about = about.copy(route = "my kitchen speaker"))))
        assertNull("a mode in words", FeedbackQueueCodec.accept(marker(about = about.copy(mode = "chatty"))))
        assertNull("a turn outcome in words", FeedbackQueueCodec.accept(timings(outcome = "talked a lot")))
        assertNull("a cue in words", FeedbackQueueCodec.accept(timings(cue = "hello there")))
        assertNull("a measure that is not one", FeedbackQueueCodec.accept(timings(missing = mapOf("anything at all" to "not_reported"))))
        assertNull("a cause in words", FeedbackQueueCodec.accept(timings(missing = mapOf("stalls" to "because I said so"))))
    }

    @Test fun `only known setting names and values are kept`() {
        assertNull(FeedbackQueueCodec.accept(marker(settings = settings + ("transcript" to "private"))))
        assertNull(FeedbackQueueCodec.accept(marker(settings = settings + ("voice_engine" to "private"))))
        val mixed = mapOf<String, Any?>("pause_ms" to 900, "hands_free" to false)
        val kept = FeedbackQueueCodec.accept(marker(settings = mixed))!!
        assertEquals(mapOf<String, Any?>("pause_ms" to 900L, "hands_free" to false), kept.settings)
        assertEquals("what is stored is what is sent", kept, FeedbackQueueCodec.accept(kept))
    }

    @Test fun `an entry with a key nobody listed, a wrong version or a wrong shape is not read back`() {
        val good = FeedbackQueueCodec.encode(Stored.Pending(marker(), 5L, false))
        assertNotNull(FeedbackQueueCodec.decode(good))
        assertNull(FeedbackQueueCodec.decode(good.replace("\"v\":1", "\"v\":2")))
        assertNull("an extra key", FeedbackQueueCodec.decode(good.replaceFirst("{\"v\":1", "{\"note\":\"x\",\"v\":1")))
        assertNull("an extra key in the record", FeedbackQueueCodec.decode(good.replace("\"call_id\"", "\"comment\":\"x\",\"call_id\"")))
        assertNull("not json", FeedbackQueueCodec.decode("fb_marker_0001"))
        assertNull("cut short", FeedbackQueueCodec.decode(good.take(good.length / 2)))
        assertNull("empty", FeedbackQueueCodec.decode(""))
        assertNull("a number where text goes", FeedbackQueueCodec.decode(good.replace("\"bot\":\"otto\"", "\"bot\":7")))
    }

    @Test fun `what is left of a marker or a tap is its id, kind, outcome and two times`() {
        val settled = Stored.Settled("fb_marker_0001", "marker", received = true, queuedAtMs = 5, settledAtMs = 9)
        val text = FeedbackQueueCodec.encode(settled)
        assertEquals(settled, FeedbackQueueCodec.decode(text))
        assertEquals(
            setOf("v", "state", "kind", "record_id", "queued_at", "settled_at"),
            (kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject).keys,
        )
        val failed = FeedbackQueueCodec.decode(FeedbackQueueCodec.encode(settled.copy(kind = "tap", received = false))) as Stored.Settled
        assertFalse(failed.received)
        assertEquals("tap", failed.kind)
    }

    @Test fun `timings leave no status, so none can be stored`() {
        val failure = runCatching { FeedbackQueueCodec.encode(Stored.Settled("fb_timings_0001", "timings", true, 1, 2)) }
        assertTrue(failure.isFailure)
    }
}
