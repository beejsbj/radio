package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.WorkRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class CommandSafetyTests {
    private fun message(id: String) =
        """{"notification_id":"$id","app_name":"Chat","title":"Sam","text":"a long private story","timestamp":1,"actions":[]}"""

    private fun phone(
        notifications: String = """{"notifications":[]}""",
        failing: Set<String> = emptySet(),
    ) = FakePhone(emptyMap(), mapOf("home" to Page(FakePhone.HOME, "Home")), "home", notifications = notifications, failing = failing)

    /** 3. Both ways of getting to a private message: straight there, and after he picked one of two. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `unplugging the headset stops the reading, however long it has gone on`(messages: Int) =
        runTest {
            val headset = MutableStateFlow(true)
            var stopped = 0
            val stop =
                object : SpeechStopHook {
                    override fun stopNow() {
                        stopped++
                    }
                }
            val phone = phone("""{"notifications":[${(1..messages).joinToString(",") { message("n$it") }}]}""")
            val talk = Talk(phone, backgroundScope, headset, stop = stop, speechEnds = false, dispatcher = StandardTestDispatcher(testScheduler))
            talk.say("read the message from Sam")
            runCurrent()
            if (messages == 2) {
                talk.say("the first one")
                runCurrent()
            }
            assertTrue("private story" in talk.aloud.joinToString(""), talk.aloud.toString())

            advanceTimeBy(5.minutes)
            runCurrent()
            assertEquals(emptyList<JobResult>(), talk.results)
            val before = stopped
            headset.value = false
            runCurrent()
            assertTrue(stopped > before)
            assertEquals(listOf(JobResult.Cancelled), talk.results)
            talk.close()
        }

    // 7
    @ParameterizedTest
    @ValueSource(strings = ["at five", "at 7 30 am", "for six", "about nine in the evening"])
    fun `a time alone sets no alarm`(said: String) = assertNull(InstantCommands.match(said))

    @Test
    fun `alarm or wake me sets one`() {
        assertEquals(InstantCommand.SetAlarm(5, 0), InstantCommands.match("set an alarm for five"))
        assertEquals(InstantCommand.SetAlarm(7, 30), InstantCommands.match("wake me at 7 30"))
        assertEquals(InstantCommand.SetAlarm(17, 0), InstantCommands.match("alarm 5 pm"))
    }

    // 8
    @ParameterizedTest
    @ValueSource(strings = ["read my notifications", "read the message from Sam", "reply to Sam saying hello"])
    fun `says that it could not read the notifications, not that there are none`(said: String) =
        talkTo(phone(failing = setOf("notification_list"))) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals(listOf("I couldn't read your notifications: it broke"), aloud)
        }

    // 9
    @Test
    fun `finished jobs are not kept for ever`() =
        runBlocking {
            val talk = Talk(phone(), this)
            repeat(CommandEngine.MAX_FINISHED_EXECUTIONS + 40) { n ->
                val events = withTimeout(2_000) { talk.engine.run(WorkRequest("job-$n", "go home")).toList() }
                assertTrue(events.any { it is JobEvent.Finished })
            }
            assertEquals(CommandEngine.MAX_FINISHED_EXECUTIONS, talk.engine.jobsKept)
            talk.close()
        }

    /** The model reads the request, the phone finds the message and takes the words from what he said. */
    @Test
    fun `replies with the words he said, to the person he named`() {
        val sam = """{"notification_id":"s","app_name":"Chat","title":"Sam","text":"are you up","timestamp":1,"actions":[{"action_id":"rs","accepts_text":true}]}"""
        val anna = """{"notification_id":"a","app_name":"Chat","title":"Anna Berg","text":"hi","timestamp":2,"actions":[{"action_id":"ra","accepts_text":true}]}"""
        val said =
            mapOf(
                "tell Sam that Anna is running late" to ("rs" to "Anna is running late"),
                "answer Anna I'm fine with it" to ("ra" to "I'm fine with it"),
                "let Sam know" to ("rs" to "know"),
                "write back to Anna's message and say see you at two" to ("ra" to "see you at two"),
                "tell Sam that's great" to ("rs" to "that's great"),
            )
        for ((words, expected) in said) {
            val phone = phone("""{"notifications":[$sam,$anna]}""")
            talkTo(phone, providers = listOf(Reads(IntentDecision.Kind.REPLY))) {
                say(words)
                ended()
            }
            assertEquals(listOf(expected), phone.replied, words)
        }
    }

    @Test
    fun `a message from somebody else is not read as the one he asked for`() =
        talkTo(phone("""{"notifications":[${message("n")}]}"""), providers = listOf(Reads(IntentDecision.Kind.READ_MESSAGES))) {
            say("what's in the message from Peter")
            assertTrue(ended() is JobResult.Failed)
            assertFalse((aloud + shown).any { "private story" in it })
            assertEquals(listOf("I couldn't find a notification from peter."), aloud)
        }

    /** A model that always reads a request as [kind]. */
    private class Reads(
        private val kind: IntentDecision.Kind,
    ) : CommandDecisionProvider {
        override val id = "reads"
        override val label = "Reads"
        override val isHosted = false
        override val trainsOnInput = false
        override val allowsScreenText = true

        override suspend fun decideIntent(request: IntentRequest) = DecisionResult.Ok(IntentDecision(kind))

        override suspend fun decideStep(request: StepRequest) = DecisionResult.Ok(StepDecision(StepAction.NOT_HERE))
    }
}
