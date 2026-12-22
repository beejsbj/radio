package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveSpeaker
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.backend.LiveUnavailableReason
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** The live voice's wire (T-225), with synthetic frames. */
class LiveProtocolTest {
    @Test fun onlyOmittedArgumentsDefaultToAnEmptyObject() {
        fun read(extra: String) = LiveProtocol.read(
            """{"type":"response.function_call_arguments.done","call_id":"read","name":"weather"$extra}""",
        ) as LiveServerEvent.ToolCall
        assertEquals("{}", read("").arguments)
        for (malformed in listOf("null", "[]", "{}", "false", "42")) {
            assertEquals("", read(""","arguments":$malformed""").arguments)
        }
    }

    @Test fun matchingAudioAndWordsKeepTheirContentIdentity() {
        val key = """"response_id":"r","item_id":"a","output_index":2,"content_index":1"""
        val expected = LiveAudioPart("a", 1, "r", 2)
        val audio = LiveProtocol.read("""{"type":"response.output_audio.delta","delta":"AQI=",$key}""")
        assertEquals(expected, (audio as LiveServerEvent.Audio).part)
        assertEquals(LiveServerEvent.AudioDone(expected), LiveProtocol.read("""{"type":"response.output_audio.done",$key}"""))
        val words = LiveProtocol.read("""{"type":"response.output_audio_transcript.done","transcript":"Yes.",$key}""")
        assertEquals(LiveServerEvent.Said("Yes.", expected), words)
    }

    @Test fun partialOrMalformedIdentityIsNeverAnonymous() {
        for (key in listOf(
            """"item_id":"a"""", """"content_index":0""", """"item_id":"","content_index":0""",
            """"item_id":"a","content_index":"0"""", """"item_id":"a","content_index":-1""",
            """"item_id":"a","content_index":0,"output_index":false""",
            """"item_id":"a","content_index":0,"response_id":null""",
        )) {
            val frame = LiveProtocol.read("""{"type":"response.output_audio.delta","delta":"AQI=",$key}""")
            assertEquals(key, null, (frame as LiveServerEvent.Audio).part)
            assertArrayEquals(byteArrayOf(1, 2), frame.pcm16)
        }
    }

    @Test fun onlyNonblankJsonStringsCanSupplySpokenWords() {
        val type = "response.output_audio_transcript.done"
        assertEquals(LiveServerEvent.Damaged, LiveProtocol.read("""{"type":"$type"}"""))
        for (value in listOf("false", "42", "null", "[]", "{}", "\"\"", "\"  \"")) {
            assertEquals(value, LiveServerEvent.Damaged, LiveProtocol.read("""{"type":"$type","transcript":$value}"""))
        }
        assertEquals(LiveServerEvent.Said("42"), LiveProtocol.read("""{"type":"$type","transcript":"42"}"""))
    }

    @Test fun `a turn goes in as text, then asks for a spoken reply`() {
        val frames = LiveProtocol.say("what's the weather like")
        assertEquals(
            """{"type":"conversation.item.create","item":{"type":"message","role":"user",""" +
                """"content":[{"type":"input_text","text":"what's the weather like"}]}}""",
            frames[0],
        )
        assertEquals("""{"type":"response.create"}""", frames[1])
    }

    @Test fun `the reply's audio, its words, and its end`() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audio = LiveProtocol.read("""{"type":"response.output_audio.delta","delta":"${Base64.getEncoder().encodeToString(pcm)}"}""")
        assertArrayEquals(pcm, (audio as LiveServerEvent.Audio).pcm16)
        assertEquals(LiveServerEvent.AudioDone(), LiveProtocol.read("""{"type":"response.output_audio.done"}"""))
        assertEquals(
            LiveServerEvent.Said("sunny all day"),
            LiveProtocol.read("""{"type":"response.output_audio_transcript.done","transcript":"sunny all day"}"""),
        )
        assertEquals(LiveServerEvent.ReplyDone(null), LiveProtocol.read("""{"type":"response.done","response":{"status":"completed"}}"""))
    }

    @Test fun `a refusal says why`() {
        assertEquals(
            LiveServerEvent.ReplyDone(LiveRefusal.Credit),
            LiveProtocol.read(
                """{"type":"response.done","response":{"status":"failed","status_details":""" +
                    """{"error":{"type":"invalid_request_error","code":"insufficient_quota"}}}}""",
            ),
        )
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Credit),
            LiveProtocol.read("""{"type":"error","error":{"type":"requests","code":"project_spend_limit_exceeded"}}"""),
        )
        // T-343 item 3: the code OpenAI sends once the prepaid balance is gone, and its broader type.
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Credit),
            LiveProtocol.read("""{"type":"error","error":{"type":"invalid_request_error","code":"credit_balance_exhausted"}}"""),
        )
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Credit),
            LiveProtocol.read("""{"type":"error","error":{"type":"insufficient_quota"}}"""),
        )
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Quota),
            LiveProtocol.read("""{"type":"error","error":{"type":"rate_limit_error","code":"rate_limit_exceeded"}}"""),
        )
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Key),
            LiveProtocol.read("""{"type":"error","error":{"type":"invalid_request_error","code":"session_expired"}}"""),
        )
        assertEquals(
            LiveServerEvent.Failed(LiveRefusal.Network),
            LiveProtocol.read("""{"type":"error","error":{"type":"server_error"}}"""),
        )
    }

    // T-343 item 2: a reply the provider cut (a content filter, a token limit, its own turn detection) is named, and
    // refused, so its turn goes to the bot; one this phone cancelled is an ordinary end.
    @Test fun `a reply the provider cut is named and refused, and one the phone cancelled is not`() {
        fun done(status: String, reason: String) = LiveProtocol.read(
            """{"type":"response.done","response":{"status":"$status","status_details":{"type":"$status","reason":"$reason"}}}""",
        )
        assertEquals(LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = "content_filter"), done("incomplete", "content_filter"))
        assertEquals(LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = "max_output_tokens"), done("incomplete", "max_output_tokens"))
        assertEquals(LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = "turn_detected"), done("cancelled", "turn_detected"))
        assertEquals(LiveServerEvent.ReplyDone(null, clientCancelled = true), done("cancelled", "client_cancelled"))
        // Any other reason is logged as "other": the log never carries what the provider put there.
        assertEquals(LiveServerEvent.ReplyDone(LiveRefusal.Network, cut = "other"), done("incomplete", "see my words"))
    }

    @Test fun `cancelling a reply that had just ended loses nothing`() {
        assertEquals(
            LiveServerEvent.Other,
            LiveProtocol.read("""{"type":"error","error":{"type":"invalid_request_error","code":"response_cancel_not_active"}}"""),
        )
    }

    @Test fun onlyUnusedFramesCanBeIgnoredDuringAQuestion() {
        assertEquals(LiveServerEvent.Other, LiveProtocol.read("""{"type":"session.created","session":{}}"""))
        assertEquals(LiveServerEvent.Damaged, LiveProtocol.read("not json"))
        for (value in listOf("null", "123", "{}", "[]", "\"\"", "\"%%%\"", "\"AQ==\"")) {
            val frame = """{"type":"response.output_audio.delta","delta":$value}"""
            assertEquals(value, LiveServerEvent.Damaged, LiveProtocol.read(frame))
        }
        assertEquals(LiveServerEvent.Damaged, LiveProtocol.read("""{"type":"response.output_audio.delta"}"""))
    }

    @Test fun `Radio keeps Burooj's lines and the live voice's, nothing else`() {
        val lines = CallRuntime.liveLines(
            listOf(
                TranscriptLine(1, Speaker.Burooj, "hi there"),
                TranscriptLine(2, Speaker.Bot("hermes"), "a relayed line"),
                TranscriptLine(3, Speaker.Radio, "hello"),
            ),
        )
        assertEquals(listOf(LiveSpeaker.Burooj, LiveSpeaker.LiveVoice), lines.map { it.speaker })
        assertEquals(listOf("hi there", "hello"), lines.map { it.text })
    }

    @Test fun `each reason the backend gives means direct mode`() {
        assertEquals(LiveRefusal.Credit, CallRuntime.liveRefusal(LiveUnavailableReason.Credit))
        assertEquals(LiveRefusal.Quota, CallRuntime.liveRefusal(LiveUnavailableReason.Quota))
        assertEquals(LiveRefusal.Key, CallRuntime.liveRefusal(LiveUnavailableReason.Key))
        assertTrue(LiveUnavailableReason.entries.all { runCatching { CallRuntime.liveRefusal(it) }.isSuccess })
    }
}
