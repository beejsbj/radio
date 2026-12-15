package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-345 item 1 (Sonnet on #35): the lock check at the moment of a spoken answer, the guard that stops someone near a
 * locked phone from answering a card, through the runtime's own path for every card answer ([CardAnswers]).
 */
class CardAnswersTest {
    private val fake = FakeBackend(Fixtures.read("bots.json"), null)
    private val sent = mutableListOf<String>()
    private val backend = object : Backend by fake {
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) { sent += "approval $approvalId $choice" }
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) { sent += "question $questionId $answer" }
    }
    private val posted = mutableListOf<CallEvent>()

    private fun TestScope.answers(startedLocked: Boolean = false, locked: Boolean = false, dryRun: Boolean = false) =
        CardAnswers(backend, startedLocked, { locked }, dryRun, this, { 7_000L }, { make -> make()?.let { posted += it } }, {})

    @Test
    fun `a yes while the phone is locked is not sent, and the call hears the card stays on the phone`() = runTest {
        val cards = answers(locked = true)

        assertTrue(cards.handle(CallAction.AnswerApproval("otto", "a_1", approved = true)))
        assertTrue(cards.handle(CallAction.AnswerQuestion("otto", "q_1", "Evening 5-9")))
        advanceUntilIdle()

        assertEquals("nothing reached the backend", emptyList<String>(), sent)
        assertEquals(
            listOf(
                CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "a_1", locked = true)),
                CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "q_1", locked = true)),
            ),
            posted,
        )
    }

    // T-345 item 3, Burooj's call: a deny is safe whoever says it, so a spoken no to an approval works while the phone is
    // locked. A yes still needs it unlocked, and so does a question's answer, whose "No" may itself do something.
    @Test
    fun `a no to an approval while the phone is locked is sent as deny, and a yes or a question's answer is not`() = runTest {
        val cards = answers(locked = true)

        cards.handle(CallAction.AnswerApproval("otto", "a_1", approved = false))
        cards.handle(CallAction.AnswerApproval("otto", "a_2", approved = true))
        cards.handle(CallAction.AnswerQuestion("otto", "q_1", "No"))
        advanceUntilIdle()

        assertEquals(listOf("approval a_1 deny"), sent)
        assertEquals(
            listOf(
                CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "a_2", locked = true)),
                CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "q_1", locked = true)),
            ),
            posted,
        )
    }

    @Test
    fun `with the phone unlocked the answer is sent, once or the choice`() = runTest {
        val cards = answers()

        cards.handle(CallAction.AnswerApproval("otto", "a_1", approved = true))
        cards.handle(CallAction.AnswerApproval("otto", "a_2", approved = false))
        cards.handle(CallAction.AnswerQuestion("otto", "q_1", "Evening 5-9"))
        advanceUntilIdle()

        assertEquals(listOf("approval a_1 once", "approval a_2 deny", "question q_1 Evening 5-9"), sent)
        assertEquals(emptyList<CallEvent>(), posted)
    }

    // PR #50 round 1 (Opus 3): a proof call skips the own-voice gate only because it is a dry run, which sends nothing to a
    // bot: a card answer it hears stays on the phone.
    @Test
    fun `a dry run answers no card, and the call hears the card stays on the phone`() = runTest {
        val cards = answers(dryRun = true)

        cards.handle(CallAction.AnswerApproval("otto", "a_1", approved = true))
        cards.handle(CallAction.AnswerQuestion("otto", "q_1", "Evening 5-9"))
        advanceUntilIdle()

        assertEquals("nothing reached the backend", emptyList<String>(), sent)
        assertEquals(
            listOf(CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "a_1")), CallEvent.Run(7_000, RunEvent.AnswerNotTaken("otto", "q_1"))),
            posted,
        )
    }

    @Test
    fun `a call started on a locked phone answers nothing, unlocked since or not`() = runTest {
        val cards = answers(startedLocked = true)

        cards.handle(CallAction.AnswerApproval("otto", "a_1", approved = true))
        cards.handle(CallAction.AnswerQuestion("otto", "q_1", "Evening 5-9"))
        // Not even a no: anyone near the microphone can start such a call (T-293 gap 7).
        cards.handle(CallAction.AnswerApproval("otto", "a_2", approved = false))
        advanceUntilIdle()

        assertEquals(emptyList<String>(), sent)
        assertEquals(3, posted.size)
    }

    @Test
    fun `other actions are not a card's answer`() = runTest {
        assertFalse(answers().handle(CallAction.DuckPlayback))
    }

    @Test
    fun `the engine is told of a lock change once, and of nothing when it stays`() {
        var locked = false
        val changes = LockChanges(told = false) { locked }

        assertEquals(null, changes.next())
        locked = true
        assertEquals(true, changes.next())
        assertEquals(null, changes.next())
        locked = false
        assertEquals(false, changes.next())
    }
}
