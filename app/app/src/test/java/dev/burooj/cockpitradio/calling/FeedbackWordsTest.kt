package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.backend.FeedbackQueueCodec
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.*
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FeedbackWordsTest {
    private val feel = CallFeedback("c_synthetic", VoiceEngine.Kokoro, 1_797_800_000_000L)
    private val request = CallAction.IncludeFeedbackWords(true, null, 11_000)
    private val question = TranscriptLine(4_000, Speaker.Burooj, "synthetic question", "turn-1")
    private val answer = TranscriptLine(5_000, Speaker.Bot("otto"), "synthetic answer", "turn-1")
    private val lines = listOf(question, answer)

    private fun mark(at: Long = 10_000, mode: CallMode = CallMode.Direct, during: MarkMoment = MarkMoment.Playing) =
        feel.marker(FeltOffMark(at, "otto", CallSettings(), "turn-1", during, mode))

    @Test fun theCallScreenCannotPutAnEarlierReceiptOnTheNewMark() {
        val first = CallUiState("otto", "Otto", feedbackMarkId = "fb_first")
        val next = first.copy(feedbackMarkId = "fb_second", feedbackStatus = "Mark pending.")
        val receipt = { state: CallUiState -> state.receiptFor("fb_first", FeedbackWords.ATTACHED) }
        assertEquals(FeedbackWords.ATTACHED, receipt(first).feedbackStatus)
        assertSame(next, receipt(next))
        assertEquals("Mark received.", next.receiptFor("fb_second", "Mark received.").feedbackStatus)
    }

    @Test fun bothModesUseTheSamePrivateIdForOneExchangeOnly() {
        for (mode in listOf(CallMode.Direct, CallMode.Live)) {
            val target = FeedbackWords(feel) { mode }
            val base = mark(mode = mode)
            target.marked(base, 9_000, verified = true)
            val synthetic = listOf(
                question.copy(turnId = "turn-0", text = "earlier"),
                question.copy(turnId = null, text = "aside"),
                question,
                if (mode == CallMode.Live) answer.copy(speaker = Speaker.Radio) else answer,
                question.copy(at = 9_500, text = "after marker began"),
            )
            assertFalse(FeedbackCodec.encode(base).contains("synthetic question"))
            val withWords = requireNotNull(target.request(request, 12_000, "otto", synthetic))
            assertEquals(base.recordId, withWords.recordId)
            assertEquals(lines.map { it.text }, withWords.transcript.map { it.text })
            assertNull(FeedbackQueueCodec.accept(withWords))
            assertTrue(target.requested) // Do not replace the first delivery result on a repeat.
            assertNull(target.request(request, 12_001, "otto", synthetic))
            val next = mark(14_000, mode)
            target.marked(next, 13_000, true)
            assertFalse(target.requested)
            assertTrue(next.transcript.isEmpty())
            assertTrue(base.transcript.isEmpty())
            assertNull(target.request(request.copy(requestedAt = 14_500), 15_000, "otto", synthetic)) // ambiguous
        }
    }

    @Test fun liveWordsMatchThePluginContractEvenWhenTheCallIsWithTheHermesBot() {
        val call = CallFeedback("c_0a1b2c3d4e5f", VoiceEngine.Kokoro, 0L) { "fb_mark_0001" }
        val marker = call.marker(FeltOffMark(51_750, "hermes", CallSettings(), "turn-1", MarkMoment.Playing, CallMode.Live))
        val target = FeedbackWords(call) { CallMode.Live }
        target.marked(marker, 51_750, verified = true)
        val exchange = listOf(
            question.copy(at = 41_900, text = "Synthetic question."),
            answer.copy(at = 42_920, speaker = Speaker.Radio, text = "Synthetic reply."),
        )
        val words = requireNotNull(target.request(request.copy(requestedAt = 52_000), 55_000, "hermes", exchange))
        assertEquals(Json.parseToJsonElement(Fixtures.read("feedback-words-live.json")),
            Json.parseToJsonElement(FeedbackCodec.encodeWords(words)))
        assertEquals("hermes", words.botId)
        assertNull(FeedbackQueueCodec.accept(words))
    }

    @Test fun twoRecentMarksCannotBecomeUnambiguousDuringThePause() {
        val target = FeedbackWords(feel) { CallMode.Direct }
        target.marked(mark(), 9_000, true)
        target.marked(mark(35_000), 34_000, true)
        val recent = listOf(question.copy(at = 30_000), answer.copy(at = 31_000))
        assertNull(target.request(request.copy(requestedAt = 38_000), 41_001, "otto", recent))
    }

    @Test fun recognizingALiveMarkerAfterFallbackCannotRestoreItsTarget() {
        val target = FeedbackWords(feel) { CallMode.Direct }
        target.invalidate() // The switch to Direct happened before recognition.
        val late = mark(7_550, CallMode.Live, MarkMoment.Listening)
        target.marked(late, 6_000, true)
        val live = listOf(question, answer.copy(speaker = Speaker.Radio))
        assertNull(target.request(request.copy(requestedAt = 10_000), 13_001, "otto", live))
        assertTrue(late.transcript.isEmpty())
    }

    @Test fun recognitionLagDoesNotRejectASeparateVerifiedRequest() {
        val target = FeedbackWords(feel) { CallMode.Direct }
        target.marked(mark(7_550), 6_000, true)
        val result = target.request(request.copy(requestedAt = 7_450), 10_451, "otto", lines)
        assertEquals(2, result?.transcript?.size)
    }

    @Test fun aLaterClaimMakesTheEarlierExchangeAmbiguousEvenWithoutAShareableId() {
        val target = FeedbackWords(feel) { CallMode.Direct }
        val original = mark()
        target.marked(original, 9_000, verified = true)
        val claimed = question.copy(at = 11_000, text = "synthetic claim", turnId = null)
        val reply = answer.copy(at = 11_800, turnId = "turn-2")
        val uploads = listOfNotNull(target.request(request, 12_000, "otto", lines + claimed + reply))
        assertTrue(uploads.isEmpty())
        assertTrue(original.transcript.isEmpty())
        assertNull(target.request(request, 12_001, "otto", lines))
    }

    @Test fun noGuessingAboutTheTargetSpeakerWindowOrEligibility() {
        fun target(verified: Boolean = true) = FeedbackWords(feel) { CallMode.Direct }.apply { marked(mark(), 9_000, verified) }
        assertNull(FeedbackWords(feel) { CallMode.Direct }.request(request, 12_000, "otto", lines))
        assertNull(target(false).request(request, 12_000, "otto", lines))
        assertNull(target().request(request.copy(allowed = false), 12_000, "otto", lines))
        assertNull(target().request(request, 12_000, "rose", lines))
        assertNull(target().request(request, 12_000, "otto", lines + question.copy(at = 11_000, turnId = "turn-2")))
        assertNull(target().request(request, 40_001, "otto", lines))
        assertNull(target().request(request, 12_000, "otto", listOf(question)))
        assertNull(target().request(request, 12_000, "otto", listOf(question, answer.copy(turnId = null))))
        assertNull(target().request(request, 12_000, "otto", listOf(question, answer.copy(speaker = Speaker.Bot("rose")))))
        assertNull(target().request(request, 12_000, "otto", listOf(question.copy(turnId = null), answer)))
        assertNull(target().apply { invalidate() }.request(request, 12_000, "otto", lines))
        val old = FeedbackWords(feel) { CallMode.Direct }.apply { marked(mark(35_000), 34_000, true) }
        assertNull(old.request(request.copy(requestedAt = 35_500), 36_000, "otto", lines))
    }

    @Test fun aLiveMarkWhileWaitingCannotAttachAudioThatOnlyBeganAfterTheMark() {
        // The transcript arrived at 5s, before any audio. The reply drained before the opt-in.
        val drained = answer.copy(speaker = Speaker.Radio, at = 10_500, readyAt = 5_000)
        fun selected(moment: MarkMoment): List<String> {
            val target = FeedbackWords(feel) { CallMode.Live }
            target.marked(mark(mode = CallMode.Live, during = moment), 9_000, verified = true)
            return target.request(request, 12_000, "otto", listOf(question, drained))?.transcript.orEmpty().map { it.text }
        }
        assertEquals(listOf(question.text, drained.text), selected(MarkMoment.Playing))
        assertEquals(listOf(question.text), selected(MarkMoment.Waiting))
    }

    @Test fun liveReplyBeforeAndAfterDrainRequiresTheExactTurnAndPreexistingWords() {
        fun target(start: Long = 9_000) = FeedbackWords(feel) { CallMode.Live }.apply { marked(mark(mode = CallMode.Live), start, true) }
        val ask = request.copy(liveTurnId = "turn-1")
        val live = answer.copy(speaker = Speaker.Radio)
        fun active(line: TranscriptLine?) = target().request(ask, 12_000, "otto", listOf(question)) { line }
        assertEquals(2, active(live)?.transcript?.size)
        assertNull(active(null))
        assertNull(active(live.copy(turnId = "turn-2")))
        assertNull(active(live.copy(at = 9_001)))
        val drained = live.copy(at = 11_000, readyAt = 5_000)
        assertEquals(5_000L, target().request(request, 12_000, "otto", listOf(question, drained))?.transcript?.last()?.atMs)
        assertNull(target().request(request, 12_000, "otto", listOf(question, drained.copy(readyAt = 9_001))))
        assertNull(target(6_000).request(request, 12_000, "otto", listOf(question, drained.copy(readyAt = 7_500))))
        assertNull(target(6_000).request(ask, 12_000, "otto", listOf(question)) { live.copy(at = 7_500) })
    }

    @Test fun statusNeverClaimsReceiptForAnOlderPendingOrFailedMark() {
        val mark = FeedbackStatus("id", FeedbackKind.Marker, FeedbackState.Pending)
        assertEquals("Mark pending.", feedbackSummary(listOf(mark)))
        assertEquals("Mark failed to confirm.", feedbackSummary(listOf(mark.copy(state = FeedbackState.Failed))))
        assertEquals("Rating received. 1 earlier pending.", feedbackSummary(listOf(mark,
            FeedbackStatus("id2", FeedbackKind.Tap, FeedbackState.Received))))
    }
}
