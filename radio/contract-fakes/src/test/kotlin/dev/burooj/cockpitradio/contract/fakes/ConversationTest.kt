package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.EngineSession
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.Said
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.VoiceInEvent
import dev.burooj.cockpitradio.contract.WorkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Both kinds of engine, wired to fake voice and tools the way the app will wire real ones. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ConversationTest {
    private val questions = Questions()
    private val voiceIn = FakeVoiceIn()
    private val voiceOut = FakeVoiceOut(instant = false)
    private val events = mutableListOf<EngineEvent>()

    /** The smallest host: passes sound and words in, and replies out. */
    private fun TestScope.host(
        session: EngineSession,
        audio: AudioUse,
    ) {
        backgroundScope.launch {
            voiceIn.listen(words = audio == AudioUse.WORDS, audio = audio == AudioUse.STREAMS).collect {
                when (it) {
                    is VoiceInEvent.SpeechStarted -> session.send(Input.SpeechStarted(it.turnId))
                    is VoiceInEvent.Heard -> session.send(Input.Words(it.turnId, it.text, it.final, spoken = true))
                    is VoiceInEvent.Audio -> session.send(Input.Audio(it.frame))
                    is VoiceInEvent.Failed -> session.close()
                }
            }
        }
        backgroundScope.launch {
            session.events.collect {
                events += it
                when (it) {
                    is EngineEvent.ReplyText -> if (it.aloud) voiceOut.say(it.replyId, it.piece)
                    is EngineEvent.ReplyAudio -> voiceOut.play(it.replyId, it.frame)
                    is EngineEvent.ReplyEnded -> voiceOut.end(it.replyId)
                    is EngineEvent.Interrupted -> voiceOut.stop()
                    else -> Unit
                }
            }
        }
    }

    private inline fun <reified T : EngineEvent> only() = events.filterIsInstance<T>().single()

    @Test
    fun `an engine that takes words hears, uses a tool, asks, is interrupted and fails`() =
        runTest {
            val tools = FakePhoneTools(questions, listOf(FakeTool("send", asksFirst = "Send “late” to Sam?")), backgroundScope)
            val engine =
                FakeEngine(scope = backgroundScope) { input ->
                    if (input is Input.Words && input.final) {
                        if (input.text == "tell Sam I'm late") {
                            useTool("send")
                            reply("Sent it to Sam just now", end = false)
                        } else {
                            fail(Failure(Failure.Kind.OFFLINE, "The network is gone"))
                        }
                    }
                }
            val session = engine.open(SessionStart(tools, questions, before = listOf(Said(Said.Who.HIM, "hello"))))
            host(session, engine.audio)

            // Heard: partial words, then the whole turn once.
            voiceIn.speak("tell Sam I'm late")
            val words = session.inputs.filterIsInstance<Input.Words>()
            assertEquals(listOf("tell", "tell Sam", "tell Sam I'm", "tell Sam I'm late"), words.map { it.text })
            assertEquals(listOf(false, false, false, true), words.map { it.final })
            assertEquals(1, words.map { it.turnId }.distinct().size)

            // Asked: nothing is done before the yes.
            val question = questions.current.filterNotNull().first()
            assertTrue(tools.acted.isEmpty())
            assertTrue(questions.answer(question.id, Answer.Picked(Option.YES.id)))
            runCurrent()
            assertEquals(1, tools.acted.size)
            assertEquals(ToolResult.Done("ok"), only<EngineEvent.ToolFinished>().result)

            // Interrupted: the engine learns what he heard.
            voiceOut.wordsHeard = 3
            session.interrupt(voiceOut.stop())
            runCurrent()
            assertEquals(Playback("reply-2", "Sent it to", 900), only<EngineEvent.Interrupted>().heard)

            // Failed: an event, and the last one.
            voiceIn.speak("again")
            runCurrent()
            assertEquals(EngineEvent.Closed(Failure(Failure.Kind.OFFLINE, "The network is gone")), events.last())
        }

    @Test
    fun `an engine that streams sound hands work over, and interrupting leaves the work alone`() =
        runTest {
            val finishWork = CompletableDeferred<Unit>()
            val worker =
                FakeWorker(scope = backgroundScope) { _, progress ->
                    progress("Opening the clock")
                    finishWork.await()
                    JobResult.Done("The clock is open")
                }
            val engine =
                FakeEngine(audio = AudioUse.STREAMS, costsMoney = true, scope = backgroundScope) { input ->
                    if (input is Input.Audio) {
                        emit(EngineEvent.Heard("t1", "open the", final = false))
                        emit(EngineEvent.Heard("t1", "open the clock", final = true))
                        emit(EngineEvent.ReplyAudio("r1", input.frame))
                        emit(EngineEvent.Spent(0.02))
                        handOver(worker, WorkRequest("job-1", "open the clock"))
                    }
                }
            val session = engine.open(SessionStart(FakePhoneTools(questions, emptyList(), backgroundScope), questions))
            host(session, engine.audio)

            voiceIn.sound(AudioFrame(ShortArray(160), 16_000))
            runCurrent()
            session.interrupt(voiceOut.stop())
            runCurrent()

            assertEquals(null, only<EngineEvent.Interrupted>().heard?.text)
            assertEquals(JobEvent.Progress("Opening the clock"), only<EngineEvent.JobUpdate>().event)

            finishWork.complete(Unit)
            runCurrent()
            val last = events.filterIsInstance<EngineEvent.JobUpdate>().last()
            assertEquals(EngineEvent.JobUpdate("job-1", JobEvent.Finished(JobResult.Done("The clock is open"))), last)
        }

    @Test
    fun `cancelling a job is not a failure, and comes once`() =
        runTest {
            val worker = FakeWorker(scope = backgroundScope) { _, _ -> CompletableDeferred<JobResult>().await() }
            val engine = FakeEngine(scope = backgroundScope) { handOver(worker, WorkRequest("job-1", "wait")) }
            val session = engine.open(SessionStart(FakePhoneTools(questions, emptyList(), backgroundScope), questions))
            host(session, engine.audio)
            session.send(Input.Words("t1", "wait", final = true, spoken = false))
            runCurrent()

            session.cancelJob("job-1")
            session.cancelJob("job-1")
            runCurrent()

            assertEquals(JobEvent.Finished(JobResult.Cancelled), only<EngineEvent.JobUpdate>().event)
            assertFalse(events.any { it is EngineEvent.Failed })
        }
}
