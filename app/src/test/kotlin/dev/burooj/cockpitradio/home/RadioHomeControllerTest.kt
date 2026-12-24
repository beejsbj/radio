package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Bot
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import dev.burooj.cockpitradio.contract.fakes.FakePhoneTools
import dev.burooj.cockpitradio.contract.fakes.FakeTool
import dev.burooj.cockpitradio.contract.fakes.FakeVoiceIn
import dev.burooj.cockpitradio.contract.fakes.FakeVoiceOut
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private class MemoryEnginePrefs(
    private var last: String = MODE_COMMAND_ID,
) : EnginePrefs {
    override fun getLastEngineId(): String = last

    override fun setLastEngineId(id: String) {
        last = id
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RadioHomeControllerTest {
    @TempDir
    lateinit var tempDir: File

    private fun store() = ConversationStore(File(tempDir, "conversation.json"))

    @Test
    fun `lists Command, Live and Direct as unavailable when no engines exist and defaults to Command`() =
        runTest {
            val controller =
                RadioHomeController(
                    engines = emptySet(),
                    tools = FakePhoneTools(Questions(), emptyList(), backgroundScope),
                    questions = Questions(),
                    voiceIn = null,
                    voiceOut = null,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )

            val state = controller.uiState.value
            assertEquals(MODE_COMMAND_ID, state.selectedModeId)
            assertEquals(listOf("command", "live", "direct"), state.modes.map { it.id })
            assertTrue(state.modes.none { it.ready })
            assertTrue(state.modes.all { !it.statusText.isNullOrBlank() })

            // Typing on an unavailable mode explains why instead of crashing.
            controller.sendTyped("open the clock")
            assertFalse(controller.uiState.value.sessionOpen)
            assertEquals(RadioPhase.ERROR, controller.uiState.value.phase)
            assertNotNull(controller.uiState.value.notice)
        }

    @Test
    fun `typing works without voice and calls real tool contract across two engines`() =
        runTest {
            val questions = Questions()
            val tools = FakePhoneTools(questions, listOf(FakeTool("open_app")), backgroundScope)
            val engineOne =
                FakeEngine(id = "fake-text", label = "Fake text", scope = backgroundScope) {
                    val call =
                        dev.burooj.cockpitradio.contract.ToolCall(
                            "one-call",
                            "open_app",
                            kotlinx.serialization.json
                                .JsonObject(emptyMap()),
                        )
                    start.tools.call(call).collect {}
                    reply("One opened it.", aloud = false)
                }
            val engineTwo =
                FakeEngine(
                    id = "fake-live",
                    label = "Fake live",
                    audio = AudioUse.STREAMS,
                    costsMoney = true,
                    scope = backgroundScope,
                ) {
                    val call =
                        dev.burooj.cockpitradio.contract.ToolCall(
                            "two-call",
                            "open_app",
                            kotlinx.serialization.json
                                .JsonObject(emptyMap()),
                        )
                    start.tools.call(call).collect {}
                    reply("Two opened it.", aloud = false)
                }
            val prefs = MemoryEnginePrefs()
            val conversationStore = store()
            val controller =
                RadioHomeController(
                    engines = setOf(engineOne, engineTwo),
                    tools = tools,
                    questions = questions,
                    voiceIn = null,
                    voiceOut = null,
                    store = conversationStore,
                    prefs = prefs,
                    scope = backgroundScope,
                )

            // Switch to first fake engine and type.
            controller.selectMode("fake-text")
            controller.sendTyped("open the clock")
            runCurrent()
            assertEquals(1, tools.acted.size)
            assertTrue(
                controller.uiState.value.entries
                    .any { it.text == "One opened it." },
            )

            // Switch to second (paid) fake engine: never auto-opens until user acts.
            controller.selectMode("fake-live")
            runCurrent()
            assertFalse(controller.uiState.value.sessionOpen)
            assertEquals("fake-live", prefs.getLastEngineId())
            assertTrue(engineTwo.sessions.isEmpty())

            controller.sendTyped("open the clock")
            runCurrent()
            assertEquals(2, tools.acted.size)
            assertTrue(
                controller.uiState.value.entries
                    .any { it.text == "Two opened it." },
            )

            // Reloading from disk brings the conversation back immediately offline.
            val reloaded = conversationStore.load()
            assertTrue(reloaded.any { it.text == "One opened it." })
            assertTrue(reloaded.any { it.text == "Two opened it." })
        }

    @Test
    fun `Heard replaces earlier text while ReplyText and tool Output append`() =
        runTest {
            val questions = Questions()
            val voiceIn = FakeVoiceIn()
            val voiceOut = FakeVoiceOut()
            val engine =
                FakeEngine(id = "command", label = "Command", scope = backgroundScope) { input ->
                    if (input is dev.burooj.cockpitradio.contract.Input.Words && input.final) {
                        emit(EngineEvent.ReplyText("r1", "First ", aloud = true))
                        emit(EngineEvent.ReplyText("r1", "second.", aloud = true))
                        emit(EngineEvent.ReplyEnded("r1"))
                    }
                }
            val controller =
                RadioHomeController(
                    engines = setOf(engine),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = voiceIn,
                    voiceOut = voiceOut,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )

            controller.onTalkTapped()
            runCurrent()
            val turn = voiceIn.start()
            voiceIn.heard(turn, "open", final = false)
            runCurrent()
            assertEquals("open", controller.uiState.value.heard)

            voiceIn.heard(turn, "open the clock", final = false)
            runCurrent()
            assertEquals("open the clock", controller.uiState.value.heard)

            voiceIn.heard(turn, "open the clock", final = true)
            runCurrent()
            assertEquals("", controller.uiState.value.heard)
            assertEquals(
                "First second.",
                controller.uiState.value.entries
                    .last { it.role == EntryRole.RADIO }
                    .text,
            )

            controller.onToolEvent("c1", ToolEvent.Output("line 1\n"))
            controller.onToolEvent("c1", ToolEvent.Output("line 2"))
            assertEquals("line 1\nline 2", controller.uiState.value.toolOutput)

            controller.onToolEvent("c1", ToolEvent.Finished(ToolResult.Done("ok")))
            controller.endSession()
            runCurrent()
            assertFalse(controller.uiState.value.sessionOpen)
        }

    @Test
    fun `questions appear on screen and ignore stale IDs`() =
        runTest {
            val questions = Questions()
            val controller =
                RadioHomeController(
                    engines = emptySet(),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = null,
                    voiceOut = null,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )

            val deferred = async { questions.ask("Send note to Alex?", listOf(Option.YES, Option.NO)) }
            runCurrent()
            val shown = controller.uiState.value.question
            assertNotNull(shown)
            assertFalse(controller.answerQuestion("wrong-id", Answer.Picked(Option.YES.id)))
            assertTrue(controller.answerQuestion(shown!!.id, Answer.Picked(Option.YES.id)))
            assertEquals(Answer.Picked(Option.YES.id), deferred.await())
            runCurrent()
            assertNull(controller.uiState.value.question)
        }

    @Test
    fun `a tap silences Radio while it still speaks a reply the engine has finished`() =
        runTest {
            val questions = Questions()
            val voiceOut = FakeVoiceOut(instant = false)
            val controller =
                RadioHomeController(
                    engines = setOf(FakeEngine(id = "command", label = "Command", scope = backgroundScope) { reply("A long answer.") }),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = FakeVoiceIn(),
                    voiceOut = voiceOut,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )
            controller.sendTyped("tell me")
            runCurrent()
            assertEquals("A long answer.", controller.uiState.value.entries.last().text)
            assertEquals(RadioPhase.SPEAKING, controller.uiState.value.phase)

            controller.onTalkTapped()
            runCurrent()
            assertEquals(RadioPhase.IDLE, controller.uiState.value.phase)
            assertTrue(controller.uiState.value.sessionOpen)
        }

    @Test
    fun `cutting off a reply keeps it on screen but tells the next session only what he heard`() =
        runTest {
            val questions = Questions()
            val voiceOut = FakeVoiceOut(instant = false)
            val engine = FakeEngine(id = "command", label = "Command", scope = backgroundScope) { reply("One two three four.") }
            val store = store()
            val controller =
                RadioHomeController(
                    engines = setOf(engine),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = FakeVoiceIn(),
                    voiceOut = voiceOut,
                    store = store,
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )
            controller.sendTyped("count")
            runCurrent()
            voiceOut.wordsHeard = 2
            controller.endSession()
            runCurrent()
            assertEquals("One two three four.", controller.uiState.value.entries.last().text)
            assertEquals("One two", store.load().toSaidHistory().last().text)

            // The fake engine numbers replies from 1 again: the voice must still say the new one.
            controller.sendTyped("again")
            runCurrent()
            assertEquals(RadioPhase.SPEAKING, controller.uiState.value.phase)
            assertEquals(2, voiceOut.said.size)
            voiceOut.finish()
            runCurrent()
            assertEquals(RadioPhase.IDLE, controller.uiState.value.phase)
        }

    @Test
    fun `picking the current mode again keeps the chosen bot`() =
        runTest {
            val questions = Questions()
            val bots = listOf("a", "b").map { Bot(id = it, name = it) }
            val engine = FakeEngine(id = "direct", label = "Direct", bots = bots, scope = backgroundScope) { reply("ok") }
            val controller =
                RadioHomeController(
                    engines = setOf(engine),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = null,
                    voiceOut = null,
                    store = store(),
                    prefs = MemoryEnginePrefs("direct"),
                    scope = backgroundScope,
                )
            controller.selectBot("b")
            controller.sendTyped("hello")
            runCurrent()
            controller.selectMode("direct")
            assertEquals("b", controller.uiState.value.selectedBotId)
            assertTrue(controller.uiState.value.sessionOpen)
        }

    @Test
    fun `a conversation that can't be saved says so, and a lost tool result isn't shown as running`() =
        runTest {
            val questions = Questions()
            val blocked = File(tempDir, "blocked").apply { writeText("not a folder") }
            val controller =
                RadioHomeController(
                    engines = setOf(FakeEngine(id = "command", label = "Command", scope = backgroundScope) { }),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = null,
                    voiceOut = null,
                    store = ConversationStore(File(blocked, "conversation.json")),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )
            controller.sendTyped("hello")
            controller.endSession()
            assertEquals("Couldn't save this conversation on the phone.", controller.uiState.value.notice)

            val store = store()
            store.save(listOf(ConversationEntry("t", EntryRole.TOOL, "open_app", status = STATUS_RUNNING)))
            assertEquals(STATUS_UNKNOWN, store.load().single().status)
        }

    @Test
    fun `spoken question stops when answered without cutting unrelated replies`() =
        runTest {
            val questions = Questions()
            val voiceIn = FakeVoiceIn()
            val innerVoice = FakeVoiceOut(instant = false)
            var stopCalls = 0
            val countingVoice =
                object : dev.burooj.cockpitradio.contract.VoiceOut by innerVoice {
                    override fun stop(): dev.burooj.cockpitradio.contract.Playback? {
                        stopCalls++
                        return innerVoice.stop()
                    }
                }
            val finishedReplies = mutableListOf<String>()
            val controller =
                RadioHomeController(
                    engines = setOf(FakeEngine(id = "command", label = "Command", scope = backgroundScope) { }),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = voiceIn,
                    voiceOut = countingVoice,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                    onReplySpeechFinished = { finishedReplies += it },
                )
            controller.onTalkTapped()
            runCurrent()
            voiceIn.speak("reply")
            runCurrent()

            val waitQ = async { questions.confirm("Reply to Sam?") }
            runCurrent()
            val q = questions.current.value!!
            assertEquals(1, innerVoice.said.size)
            assertEquals("Reply to Sam?", innerVoice.said.values.single())

            questions.answer(q.id, Answer.Picked(Option.YES.id))
            runCurrent()
            assertTrue(waitQ.await())
            assertEquals(1, stopCalls)
            assertTrue(finishedReplies.isNotEmpty())
        }

    private suspend fun kotlinx.coroutines.test.TestScope.spokenTo(
        questions: Questions,
        voiceIn: FakeVoiceIn,
        voiceOut: VoiceOut,
        onlyHeHears: Boolean = false,
        onFinished: (String) -> Unit = {},
    ) = RadioHomeController(
        engines = setOf(FakeEngine(id = "command", label = "Command", scope = backgroundScope) { }),
        tools = FakePhoneTools(questions, emptyList(), backgroundScope),
        questions = questions,
        voiceIn = voiceIn,
        voiceOut = voiceOut,
        store = store(),
        prefs = MemoryEnginePrefs(),
        scope = backgroundScope,
        onReplySpeechFinished = onFinished,
        onlyHeHears = { onlyHeHears },
    ).also {
        it.onTalkTapped()
        runCurrent()
        voiceIn.speak("open the clock")
        runCurrent()
    }

    @Test
    fun `a question that comes after he ended the session stays on the screen`() =
        runTest {
            val questions = Questions()
            val voiceOut = FakeVoiceOut(instant = false)
            val controller = spokenTo(questions, FakeVoiceIn(), voiceOut)
            controller.endSession()
            runCurrent()

            val waiting = async { questions.confirm("May I delete the draft?") }
            runCurrent()
            assertEquals("May I delete the draft?", controller.uiState.value.question?.text)
            assertTrue(voiceOut.said.isEmpty(), voiceOut.said.toString())

            // Typing starts a new session, and what he types is not answered aloud
            controller.sendTyped("hello")
            questions.answer(questions.current.value!!.id, Answer.Picked(Option.NO.id))
            waiting.await()
            val typed = async { questions.confirm("And this one?") }
            runCurrent()
            assertTrue(voiceOut.said.isEmpty(), voiceOut.said.toString())
            typed.cancel()
        }

    @Test
    fun `one reply that can't be spoken doesn't end the others`() =
        runTest {
            val questions = Questions()
            val failures = MutableSharedFlow<VoiceOutEvent>(extraBufferCapacity = 1)
            var stops = 0
            val inner = FakeVoiceOut(instant = false)
            val voiceOut =
                object : VoiceOut by inner {
                    override val events = merge(inner.events, failures)

                    override fun stop(): Playback? {
                        stops++
                        return inner.stop()
                    }
                }
            val finished = mutableListOf<String>()
            val controller = spokenTo(questions, FakeVoiceIn(), voiceOut, onFinished = { finished += it })
            val waiting = async { questions.confirm("Open the garage?") }
            runCurrent()

            failures.emit(VoiceOutEvent.Failed(Playback("another", null, 0), Failure(Failure.Kind.OTHER, "No voice")))
            runCurrent()
            assertEquals(listOf("another"), finished)
            assertEquals("No voice", controller.uiState.value.notice)

            // The question is still being read out, so his answer cuts it off
            questions.answer(questions.current.value!!.id, Answer.Picked(Option.YES.id))
            runCurrent()
            assertTrue(waiting.await())
            assertEquals(1, stops)
        }

    @Test
    fun `a private question is only read out in full when nobody else can hear it`() =
        runTest {
            for (onlyHeHears in listOf(true, false)) {
                val questions = Questions()
                val voiceOut = FakeVoiceOut(instant = false)
                val controller = spokenTo(questions, FakeVoiceIn(), voiceOut, onlyHeHears)
                val waiting = async { questions.confirm("Reply “on my way” to Nina?", aloud = "Reply “on my way”?") }
                runCurrent()
                assertEquals("Reply “on my way” to Nina?", controller.uiState.value.question?.text)
                assertEquals(listOf(if (onlyHeHears) "Reply “on my way” to Nina?" else "Reply “on my way”?"), voiceOut.said.values.toList())
                waiting.cancel()
            }
        }
}
