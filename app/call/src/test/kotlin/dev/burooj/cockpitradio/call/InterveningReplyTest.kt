package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The last speaker's question can be unrelated to a card that's still open. */
class InterveningReplyTest {
    @Test fun yesAfterOttosQuestionCannotApproveRosesCard() = answer("yes")
    @Test fun noAfterOttosQuestionCannotDenyRosesCard() = answer("no")

    @Test fun aStopReportQuotingAResultCanAskADifferentQuestion() {
        var number = 0
        val cards = SpokenApprovals("direct", object : SpokenApprovals.Mouth {
            override fun say(at: Long, bot: CallBot, text: String, reading: Boolean) =
                listOf<CallAction>(CallAction.Speak("line-${++number}", text, bot.voice))
            override fun cue(cue: Cue) = emptyList<CallAction>()
        }).apply { startedLocked = false }
        fun play(at: Long): String {
            val line = cards.quiet(at).filterIsInstance<CallAction.Speak>().single()
            cards.interveningReply(line.utteranceId)
            cards.playback(at, line.utteranceId, PlaybackState.Started)
            cards.playback(at + 3_000, line.utteranceId, PlaybackState.Finished)
            return line.text
        }
        cards.requested(0, CallBot("rose", "Rose"), RunEvent.ApprovalRequested("rose", "save", "save the list"))
        val reading = play(0)
        val question = "Two invoices. Want the dates?"
        cards.reportChange(CallBot("otto", "Otto"), Corrections.finished(question))
        assertTrue(question in play(4_000))
        val answer = cards.heard(9_000, "yes", spokenFrom = 8_000)!!
        assertTrue(answer.none { it is CallAction.AnswerApproval || it is CallAction.AskJudge })
        assertEquals(reading, play(10_000))
    }

    private fun answer(words: String) {
        val otto = CallBot("otto", "Otto")
        val rose = CallBot("rose", "Rose")
        val call = CallTimeline(CallEngine("direct")).apply {
            judge = FallbackJudge(null)
            at(0) { CallEvent.CallStarted(it, otto, CallMode.Direct, roster = listOf(otto, rose), startedLocked = false) }
            ticks(untilMs = 32_000)
            backend.answers("otto", "Two invoices. Want the dates?", afterMs = 7_000)
            backend.answers("rose", "Hello.")
            at(8_000) { CallEvent.Run(it, RunEvent.ApprovalRequested("rose", "save", "save the list")) }
        }
        fun talk(at: Long, text: String) {
            call.at(at) { CallEvent.TalkPressed(it) }
            call.burooj.says(text, at + 100, at + 1_400)
            call.at(at + 1_500) { CallEvent.TalkReleased(it) }
        }
        talk(500, "Otto, check my email")
        talk(4_000, "Rose, hello")
        talk(16_000, words)
        call.run(23_000)

        val card = call.speaker.spoken.first { "Rose" in it.text && "Yes or no?" in it.text }
        assertTrue(call.speaker.spoken.single { "Two invoices" in it.text }.at in card.at until 16_000)
        assertEquals(emptyList<CallAction>(), call.backend.cardAnswers)
        assertEquals(2, call.speaker.spoken.count { it.text == card.text })

        talk(24_000, words)
        call.run(32_000)
        assertEquals(listOf(CallAction.AnswerApproval("rose", "save", words == "yes")), call.backend.cardAnswers)
    }
}
