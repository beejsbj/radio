package dev.burooj.cockpitradio.backend

import dev.burooj.cockpitradio.calling.FeedbackWords
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * T-214: the app sends exactly the feedback records the plugin's tests store (seam 2). The request
 * bodies are the contract fixtures `feedback-*.json`, recorded by plugin/cockpit/tests/test_feedback.py.
 */
class FeedbackCodecTest {
    private val settings = linkedMapOf<String, Any?>(
        "hands_free" to true, "end_of_turn" to "turn_model", "pause_ms" to 1200L,
        "turn_model_max_pause_ms" to 3000L, "hold_on_max_ms" to 30000L, "voice_engine" to "kokoro",
    )

    private val tap = FeedbackRecord.Tap("fb_tap_0001", "c_0a1b2c3d4e5f", "otto", "2026-12-13T21:04:05.000Z", settings, feltGood = false)

    /** As a T-214 app sent it; T-310's marker adds [FeedbackRecord.Marker.about]. */
    private val marker = FeedbackRecord.Marker(
        "fb_mark_0001", "c_0a1b2c3d4e5f", "otto", "2026-12-13T21:03:10.000Z", settings, atMs = 51_750,
        transcript = listOf(
            FeedbackRecord.Marker.Line(41_900, "burooj", null, "what's the weather"),
            FeedbackRecord.Marker.Line(42_920, "bot", "otto", "It's sunny all day."),
            FeedbackRecord.Marker.Line(51_750, "burooj", null, "and remind me the locker code is 7 3 9 1 zebra"),
        ),
    )

    private val markerT310 = marker.copy(about = FeedbackRecord.Marker.About("c_0a1b2c3d4e5f-turn-4", "waiting", "direct", "bluetooth", true))

    /** As a T-214 app sent them; T-310's are in CallFeedbackTest, through the real engine, as `feedback-timings.json`. */
    private val timings = FeedbackRecord.Timings(
        "fb_time_0001", "c_0a1b2c3d4e5f", "rose", "2026-12-13T21:04:00.000Z", settings,
        turns = listOf(
            FeedbackRecord.Timings.Turn("c_0a1b2c3d4e5f-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, 550, 2_070, "spoken"),
            FeedbackRecord.Timings.Turn("c_0a1b2c3d4e5f-turn-2", "rose", 9_200, 9_750, 10_150, null, 550, null, "no_answer"),
        ),
    )

    private fun sameJson(fixture: String, encoded: String) =
        assertEquals(Json.parseToJsonElement(Fixtures.read(fixture)), Json.parseToJsonElement(encoded))

    @Test fun `the after-call tap is the contract's record`() = sameJson("feedback-tap.json", FeedbackCodec.encode(tap))

    @Test fun `the spoken marker is the contract's record`() = sameJson("feedback-marker.json", FeedbackCodec.encode(markerT310))

    // T-310: a record without what T-310 adds is still the T-214 record, field for field: nothing is invented.
    @Test fun `a marker without its turn is the T-214 record`() = sameJson("feedback-marker-t214.json", FeedbackCodec.encode(marker))

    @Test fun `timings without their waits are the T-214 record`() = sameJson("feedback-timings-t214.json", FeedbackCodec.encode(timings))

    @Test fun `the T-214 shape of a T-310 marker is the T-214 record`() =
        sameJson("feedback-marker-t214.json", FeedbackCodec.encode(markerT310.inT214Shape()))

    private val server = MockWebServer()
    private lateinit var backend: HermesBackend

    @Before fun setUp() {
        server.start()
        backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "cpr_test" })
    }

    @After fun tearDown() = server.close()

    @Test fun `a record is posted to the intake as JSON, with the device key`() = runTest {
        server.enqueue(MockResponse.Builder().code(201).addHeader("Content-Type", "application/json")
            .body(Fixtures.read("feedback-stored.json")).build())

        backend.sendFeedback(tap)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/cockpit/v0/feedback", request.url.encodedPath)
        assertEquals("Bearer cpr_test", request.headers["Authorization"])
        // The plugin takes application/json only (it refuses every type that could carry audio).
        assertEquals("application/json", request.headers["Content-Type"]!!.substringBefore(";").trim())
        assertEquals(Json.parseToJsonElement(Fixtures.read("feedback-tap.json")), Json.parseToJsonElement(request.body!!.utf8()))
    }

    @Test fun `a refusal of audio is final, not retried`() = runTest {
        server.enqueue(MockResponse.Builder().code(415).addHeader("Content-Type", "application/json")
            .body(Fixtures.read("feedback-audio-refused.json")).build())

        try {
            backend.sendFeedback(tap)
            fail("the refusal was not reported")
        } catch (e: BackendException.Http) {
            assertEquals(415, e.status)
            assertFalse(e.retryable)
        }
    }

    private fun answer(body: String) = server.enqueue(MockResponse.Builder().code(200).body(body).build())
    private val receipt = """{"contract":"v0","kind":"marker","record_id":"fb_mark_0001","stored":true,"duplicate":true}"""
    private val modern = receipt.dropLast(1) + ""","accepts_words":true}"""

    @Test fun onlyAnExactReceiptCounts() = runTest {
        for (bad in listOf("{}", "not json", receipt.replace("0001", "0002"), receipt.replace("marker", "tap"),
            receipt.replace("true", "false"), receipt.replace("duplicate", "unrecognized"))) {
            answer(bad)
            try {
                backend.sendFeedback(markerT310.copy(transcript = emptyList()))
                fail("mistook a bad receipt for delivery")
            } catch (_: BackendException.BadAnswer) {}
        }
    }

    @Test fun noFeedbackOrKeyOnAnUntrustedCleartextConnection() = runTest {
        val unsafe = HermesBackend("http://example.invalid/cockpit/v0", deviceKey = { error("read key") })
        try {
            unsafe.sendFeedback(tap)
            fail("untrusted connection")
        } catch (_: BackendException.NotPermitted) {}
        assertEquals(FeedbackWords.UNAVAILABLE, FeedbackWords.attach(unsafe, markerT310))
    }

    @Test fun oldPluginNeverGetsWords() = runTest {
        answer(receipt)
        try {
            backend.attachFeedbackWords(markerT310.copy(transcript = marker.transcript.take(2)))
            fail("old intake cannot attach")
        } catch (e: BackendException.Http) { assertEquals(404, e.status) }
        assertEquals(1, server.requestCount)
        assertEquals(FeedbackCodec.encode(markerT310.copy(transcript = emptyList())), server.takeRequest().body!!.utf8())
    }

    @Test fun aPluginThatAcceptsWordsButRefusesRadioKeepsTheMarkWithoutASecondUpload() = runTest {
        answer(modern)
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"bad_request"}""").build())
        val live = markerT310.copy(about = markerT310.about!!.copy(mode = "live"), transcript = listOf(
            FeedbackRecord.Marker.Line(41_900, "burooj", null, "Synthetic question."),
            FeedbackRecord.Marker.Line(42_920, "radio", null, "Synthetic reply."),
        ))
        var receipts = 0
        assertEquals(FeedbackWords.UNAVAILABLE, FeedbackWords.attach(backend, live) { receipts++ })
        assertEquals(1, receipts)
        assertEquals(2, server.requestCount)
        assertEquals(FeedbackCodec.encode(live.copy(transcript = emptyList())), server.takeRequest().body!!.utf8())
        sameJson("feedback-words-live.json", server.takeRequest().body!!.utf8())
    }

    @Test fun onlyExplicitWordsUseTheSecondRouteForTheSameMarker() = runTest {
        answer(modern)
        answer(receipt.dropLast(1) + ""","words_attached":true}""")
        var receipts = 0
        backend.attachFeedbackWords(markerT310.copy(transcript = marker.transcript.take(2))) {
            assertEquals(1, server.requestCount)
            receipts++
        }
        assertEquals(1, receipts)
        val first = server.takeRequest()
        assertEquals("/cockpit/v0/feedback", first.url.encodedPath)
        assertEquals(FeedbackCodec.encode(markerT310.copy(transcript = emptyList())), first.body!!.utf8())
        val second = server.takeRequest()
        assertEquals("/cockpit/v0/feedback/words", second.url.encodedPath)
        assertEquals(FeedbackCodec.encodeWords(markerT310.copy(transcript = marker.transcript.take(2))), second.body!!.utf8())
        try {
            backend.sendFeedback(markerT310)
            fail("ordinary sends cannot carry words")
        } catch (_: IllegalArgumentException) {}
        assertEquals(2, server.requestCount)
    }

    @Test fun missingWordsReceiptIsUnconfirmed() = runTest {
        answer(modern)
        answer(receipt)
        try {
            backend.attachFeedbackWords(markerT310.copy(transcript = marker.transcript.take(2)))
            fail("a marker receipt does not confirm words")
        } catch (_: BackendException.BadAnswer) {}
    }

    @Test fun distinguishRefusalFromAnUnconfirmedWordsUploadWithoutReplayingIt() = runTest {
        val eligible = markerT310.copy(transcript = marker.transcript.take(2))
        // Ambiguous preflight. No attempt to upload words.
        answer("{}")
        assertEquals(FeedbackWords.UNAVAILABLE, FeedbackWords.attach(backend, eligible))
        assertEquals(1, server.requestCount)
        // A cut-off answer after transmission cannot tell us whether the words were kept.
        answer(modern)
        answer("{")
        assertEquals(FeedbackWords.UNKNOWN, FeedbackWords.attach(backend, eligible))
        assertEquals(3, server.requestCount)
        repeat(2) { assertEquals("/cockpit/v0/feedback", server.takeRequest().url.encodedPath) }
        assertEquals("/cockpit/v0/feedback/words", server.takeRequest().url.encodedPath)
    }

    @Test fun aServerAskingForAnImmediateRetryCannotReplayWords() = runTest {
        answer(modern)
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("{}").build())
        answer(receipt.dropLast(1) + ""","words_attached":true}""")
        val eligible = markerT310.copy(transcript = marker.transcript.take(2))
        assertEquals(FeedbackWords.UNKNOWN, FeedbackWords.attach(backend, eligible))
        assertEquals(2, server.requestCount)
    }

    @Test fun neverRedirectAnAttachmentOrItsKey() = runTest {
        answer(modern)
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", server.url("/elsewhere")).build())
        try {
            backend.attachFeedbackWords(markerT310.copy(transcript = marker.transcript.take(2)))
            fail("redirect cannot confirm delivery")
        } catch (e: BackendException.Http) { assertEquals(307, e.status) }
        assertEquals(2, server.requestCount)
    }
}
