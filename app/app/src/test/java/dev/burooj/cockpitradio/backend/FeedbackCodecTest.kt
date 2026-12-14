package dev.burooj.cockpitradio.backend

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

    private val marker = FeedbackRecord.Marker(
        "fb_mark_0001", "c_0a1b2c3d4e5f", "otto", "2026-12-13T21:03:10.000Z", settings, atMs = 51_750,
        transcript = listOf(
            FeedbackRecord.Marker.Line(41_900, "burooj", null, "what's the weather"),
            FeedbackRecord.Marker.Line(42_920, "bot", "otto", "It's sunny all day."),
            FeedbackRecord.Marker.Line(51_750, "burooj", null, "and remind me the locker code is 7 3 9 1 zebra"),
        ),
    )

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

    @Test fun `the spoken marker is the contract's record`() = sameJson("feedback-marker.json", FeedbackCodec.encode(marker))

    @Test fun `a call's timings are the contract's record`() = sameJson("feedback-timings.json", FeedbackCodec.encode(timings))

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
}
