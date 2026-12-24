package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QuestionsTest {
    private val questions = Questions()
    private val yes = Answer.Picked(Option.YES.id)

    private fun askedId() = questions.current.value!!.id

    @Test
    fun `a yes counts once, and a repeat does nothing`() =
        runTest {
            val sending = async { questions.confirm("Send it?") }
            runCurrent()
            val id = askedId()

            assertTrue(questions.answer(id, yes))
            assertFalse(questions.answer(id, yes))
            assertTrue(sending.await())
            assertNull(questions.current.value)
        }

    @Test
    fun `a yes to what was asked before doesn't answer the changed request`() =
        runTest {
            val first = async { questions.confirm("Send it to Sam?") }
            runCurrent()
            val oldId = askedId()
            first.cancelAndJoin()
            val second = async { questions.confirm("Send it to Samir?") }
            runCurrent()

            assertNotEquals(oldId, askedId())
            assertFalse(questions.answer(oldId, yes))
            assertTrue(second.isActive)
            questions.answer(askedId(), Answer.Picked(Option.NO.id))
            assertFalse(second.await())
        }

    @Test
    fun `the newest question goes first, and the older one comes back`() =
        runTest {
            val bot = async { questions.confirm("Bot's question?") }
            runCurrent()
            val botId = askedId()
            val sending = async { questions.confirm("Send it?") }
            runCurrent()
            assertEquals("Send it?", questions.current.value?.text)
            assertFalse(questions.answer(botId, yes))

            questions.answer(askedId(), yes)
            assertTrue(sending.await())
            assertEquals(botId, askedId())
            assertTrue(bot.isActive)
            questions.answer(botId, yes)
            assertTrue(bot.await())
        }

    @Test
    fun `an answer the question doesn't take leaves it open`() =
        runTest {
            val bot = async { questions.ask("Run it?", listOf(Option("once", "Allow once"), Option("deny", "Deny"))) }
            runCurrent()

            assertFalse(questions.answer(askedId(), yes))
            assertFalse(questions.answer(askedId(), Answer.Text("go on")))
            assertTrue(questions.answer(askedId(), Answer.Picked("once")))
            assertEquals(Answer.Picked("once"), bot.await())
        }

    @Test
    fun `a yes that a model read out of his words is no yes`() =
        runTest {
            val sending = async { questions.confirm("Send it?") }
            runCurrent()
            questions.answer(askedId(), Answer.Picked(Option.YES.id, guessed = true))
            assertFalse(sending.await())
            assertTrue(Answer.Picked("once", guessed = true).picks("once"))
            assertFalse(Answer.Text("once").picks("once"))
        }

    @Test
    fun `free text is taken when there are no options, and isn't printed`() =
        runTest {
            val bot = async { questions.ask("Which password?", secret = true) }
            runCurrent()
            questions.answer(askedId(), Answer.Text("hunter2"))

            assertEquals("hunter2", (bot.await() as Answer.Text).text)
            assertFalse(bot.await().toString().contains("hunter2"))
        }
}
