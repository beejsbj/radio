package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Bot
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import dev.burooj.cockpitradio.contract.fakes.FakePhoneTools
import dev.burooj.cockpitradio.contract.fakes.FakeSession
import dev.burooj.cockpitradio.contract.fakes.FakeTool
import dev.burooj.cockpitradio.contract.fakes.FakeVoiceIn
import dev.burooj.cockpitradio.contract.fakes.FakeVoiceOut
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
    fun `talking over a reply tells the engine what he heard before it gets the new turn`() =
        runTest {
            for (stoppedFirst in listOf(true, false)) {
                val questions = Questions()
                val voiceOut = FakeVoiceOut(instant = false)
                val voiceIn = FakeVoiceIn()
                val heard = mutableListOf<String>()
                val engine =
                    FakeEngine(id = "command", label = "Command", scope = backgroundScope) { input ->
                        if (input is Input.Words && input.final) reply("One two three four.", end = false)
                    }
                val controller =
                    RadioHomeController(
                        engines = setOf(engine),
                        tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                        questions = questions,
                        voiceIn = voiceIn,
                        voiceOut = voiceOut,
                        store = ConversationStore(File(tempDir, "talk-over-$stoppedFirst.json")),
                        prefs = MemoryEnginePrefs(),
                        scope = backgroundScope,
                    )
                controller.onTalkTapped()
                runCurrent()
                voiceIn.speak("count")
                runCurrent()
                voiceOut.wordsHeard = 2
                if (stoppedFirst) voiceOut.stop() // RadioVoiceIn does this itself
                voiceIn.speak("what about Friday")
                runCurrent()

                val entries = controller.uiState.value.entries
                heard += entries.mapNotNull { it.heard }
                assertEquals(listOf("One two"), heard)
                assertEquals(listOf("count", "One two three four.", "what about Friday", "One two three four."), entries.map { it.text })
                assertEquals(RadioPhase.SPEAKING, controller.uiState.value.phase)
            }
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

    private fun TestScope.named(voiceIn: FakeVoiceIn): RadioHomeController {
        val otto = Bot("otto-id", "Otto")
        val questions = Questions()
        return RadioHomeController(
            engines =
                setOf(
                    FakeEngine(id = "command", label = "Command", scope = backgroundScope) { },
                    FakeEngine(id = "live", label = "Live", costsMoney = true, scope = backgroundScope) { },
                    FakeEngine(id = "direct", label = "Direct", bots = listOf(Bot("rose-id", "Rose"), otto), scope = backgroundScope) { },
                ),
            tools = FakePhoneTools(questions, emptyList(), backgroundScope),
            questions = questions,
            voiceIn = voiceIn,
            voiceOut = null,
            store = store(),
            prefs = MemoryEnginePrefs(),
            scope = backgroundScope,
        )
    }

    @Test
    fun `a bot's name starts listening to that bot, and any other name keeps the mode`() =
        runTest {
            val controller = named(FakeVoiceIn())
            assertNull(controller.startByName("otto"))
            assertEquals("direct", controller.uiState.value.selectedModeId)
            assertEquals("otto-id", controller.uiState.value.selectedBotId)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)

            assertNull(controller.startByName("Radio"))
            assertEquals("direct", controller.uiState.value.selectedModeId)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
        }

    @Test
    fun `a name never opens a mode that costs money`() =
        runTest {
            val controller = named(FakeVoiceIn())
            controller.selectMode("live")
            controller.startByName("Radio")
            assertEquals("command", controller.uiState.value.selectedModeId)
        }

    @Test
    fun `a name never talks into a paid conversation that is still open`() =
        runTest {
            val controller = named(FakeVoiceIn())
            controller.selectMode("live")
            controller.sendTyped("hello")
            assertTrue(controller.uiState.value.sessionOpen)
            controller.startByName("Radio")
            assertEquals("command", controller.uiState.value.selectedModeId)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
        }

    @Test
    fun `started by name, it stops after a while of quiet but not while he talks`() =
        runTest {
            val voiceIn = FakeVoiceIn()
            val controller = named(voiceIn)
            controller.startByName("Radio")
            advanceTimeBy(15_000)
            val turn = voiceIn.start()
            voiceIn.heard(turn, "hold on", final = false)
            advanceTimeBy(50_000)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
            voiceIn.heard(turn, "", final = true)
            advanceTimeBy(19_000)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
            advanceTimeBy(2_000)
            assertEquals(RadioPhase.IDLE, controller.uiState.value.phase)
        }

    @Test
    fun `started by hand, it listens until told to stop`() =
        runTest {
            val controller = named(FakeVoiceIn())
            controller.onTalkTapped()
            advanceTimeBy(120_000)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
        }

    @Test
    fun `saying he was cut off stops the answer, is marked, and never reaches the engine`() =
        runTest {
            val questions = Questions()
            val voiceIn = FakeVoiceIn()
            val voiceOut = FakeVoiceOut(instant = false)
            val engine =
                FakeEngine(id = "command", label = "Command", scope = backgroundScope) { input ->
                    if (input is Input.Words && input.final && input.text.isNotBlank()) reply("You said: ${input.text}")
                }
            val marked = mutableListOf<FeltOff.Kind>()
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
                    onFeltOff = { kind, _, _ -> marked += kind },
                )
            controller.onTalkTapped()
            runCurrent()
            voiceIn.speak("what time does the")
            runCurrent()
            assertEquals(RadioPhase.SPEAKING, controller.uiState.value.phase)

            val turn = voiceIn.start()
            voiceIn.heard(turn, "you cut me off", final = false)
            runCurrent()
            assertEquals(emptyList<FeltOff.Kind>(), marked, "he may be saying more")
            voiceIn.heard(turn, "you cut me off", final = true)
            runCurrent()
            assertEquals(listOf(FeltOff.Kind.CUT_OFF), marked)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
            val words = engine.sessions.single().inputs.filterIsInstance<Input.Words>().filter { it.final }.map { it.text }
            assertEquals(listOf("what time does the", ""), words)
            assertTrue(controller.uiState.value.entries.none { it.text.contains("cut me off") })
        }

    @Test
    fun `his name for Radio starts listening even while a typed request is being worked on`() =
        runTest {
            val controller = named(FakeVoiceIn())
            controller.sendTyped("book a table")
            assertEquals(RadioPhase.THINKING, controller.uiState.value.phase)
            assertNull(controller.startByName("Radio"))
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
        }

    @Test
    fun `the quiet deadline waits while he speaks, before any words are made out`() =
        runTest {
            val voiceIn = FakeVoiceIn()
            val controller = named(voiceIn)
            controller.startByName("Radio")
            advanceTimeBy(19_000)
            val turn = voiceIn.start()
            advanceTimeBy(5_000)
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
            voiceIn.heard(turn, "", final = true)
            advanceTimeBy(21_000)
            assertEquals(RadioPhase.IDLE, controller.uiState.value.phase)
        }

    @Test
    fun `cut off before the answer began, he stops it, and any other aside lets it go on`() =
        runTest {
            val voiceIn = FakeVoiceIn()
            val questions = Questions()
            val engine = FakeEngine(id = "command", label = "Command", scope = backgroundScope) { }
            val controller =
                RadioHomeController(
                    engines = setOf(engine),
                    tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                    questions = questions,
                    voiceIn = voiceIn,
                    voiceOut = null,
                    store = store(),
                    prefs = MemoryEnginePrefs(),
                    scope = backgroundScope,
                )
            controller.onTalkTapped()
            runCurrent()
            voiceIn.speak("what time does the")
            voiceIn.speak("that felt off")
            runCurrent()
            assertEquals(RadioPhase.THINKING, controller.uiState.value.phase)
            voiceIn.speak("you cut me off")
            runCurrent()
            assertEquals(RadioPhase.LISTENING, controller.uiState.value.phase)
        }

    private class Talk(
        val controller: RadioHomeController,
        val voiceIn: FakeVoiceIn,
        val voiceOut: FakeVoiceOut,
        val engine: FakeEngine,
    ) {
        var listening = false
    }

    private fun TestScope.talk(script: suspend FakeSession.(Input.Words) -> Unit): Talk {
        val questions = Questions()
        val voiceIn = FakeVoiceIn()
        val voiceOut = FakeVoiceOut(instant = false)
        lateinit var talk: Talk
        val mic =
            object : VoiceIn {
                override fun listen(
                    words: Boolean,
                    audio: Boolean,
                ) = voiceIn.listen(words, audio).onStart { talk.listening = true }.onCompletion { talk.listening = false }
            }
        val engine =
            FakeEngine(id = "command", label = "Command", scope = backgroundScope) { input ->
                if (input is Input.Words && input.final && input.text.isNotBlank()) script(input)
            }
        val controller =
            RadioHomeController(
                engines = setOf(engine),
                tools = FakePhoneTools(questions, emptyList(), backgroundScope),
                questions = questions,
                voiceIn = mic,
                voiceOut = voiceOut,
                store = store(),
                prefs = MemoryEnginePrefs(),
                scope = backgroundScope,
            )
        talk = Talk(controller, voiceIn, voiceOut, engine)
        return talk
    }

    @Test
    fun `started by name, the microphone closes after a failure too`() =
        runTest {
            val talk = talk { emit(EngineEvent.Failed(Failure(Failure.Kind.OFFLINE, "offline"))) }
            talk.controller.startByName("Radio")
            runCurrent()
            talk.voiceIn.speak("something off the television")
            runCurrent()
            assertEquals(RadioPhase.ERROR, talk.controller.uiState.value.phase)
            assertTrue(talk.listening, "he can try again")
            advanceTimeBy(21_000)
            assertFalse(talk.listening)
            assertEquals("offline", talk.controller.uiState.value.notice)
        }

    @Test
    fun `started by name, the microphone closes in the end whatever happens`() =
        runTest {
            val talk = talk { }
            talk.controller.startByName("Radio")
            runCurrent()
            talk.voiceIn.start() // and no words ever follow
            advanceTimeBy(60_000)
            assertTrue(talk.listening)
            advanceTimeBy(600_000)
            assertFalse(talk.listening)

            talk.controller.startByName("Radio")
            runCurrent()
            talk.voiceIn.speak("a question that never gets an answer")
            advanceTimeBy(60_000)
            assertTrue(talk.listening)
            advanceTimeBy(600_000)
            assertFalse(talk.listening)
            assertEquals(RadioPhase.THINKING, talk.controller.uiState.value.phase, "it is still being worked on")
        }

    @Test
    fun `cut off, he never hears the answer to half a sentence, but does hear the next one`() =
        runTest {
            for (saysWhichTurn in listOf(true, false)) {
                val talk =
                    talk { input ->
                        delay(5_000)
                        reply("Answer to: ${input.text}", turnId = input.turnId.takeIf { saysWhichTurn })
                    }
                talk.controller.onTalkTapped()
                runCurrent()
                talk.voiceIn.speak("what time does the")
                runCurrent()
                talk.voiceIn.speak("you cut me off")
                advanceTimeBy(6_000)
                assertEquals(emptyMap<String, String>(), talk.voiceOut.said)
                assertTrue(talk.controller.uiState.value.entries.none { it.text == "Answer to: what time does the" })
                assertEquals(RadioPhase.LISTENING, talk.controller.uiState.value.phase)

                talk.voiceIn.speak("what time does the ferry leave")
                advanceTimeBy(6_000)
                assertEquals(listOf("Answer to: what time does the ferry leave"), talk.voiceOut.said.values.toList())
                talk.controller.endSession()
            }
        }

    @Test
    fun `cut off, the late answer stays away even when he has asked again by then`() =
        runTest {
            val talk =
                talk { input ->
                    delay(5_000)
                    reply("Answer to: ${input.text}", turnId = input.turnId)
                }
            talk.controller.onTalkTapped()
            runCurrent()
            talk.voiceIn.speak("what time does the")
            talk.voiceIn.speak("you cut me off")
            talk.voiceIn.speak("what time does the ferry leave")
            advanceTimeBy(6_000)
            assertEquals(listOf("Answer to: what time does the ferry leave"), talk.voiceOut.said.values.toList())
            assertEquals(RadioPhase.SPEAKING, talk.controller.uiState.value.phase)
        }

    @Test
    fun `closing the app ends a conversation started by hand, and leaves one started by name`() =
        runTest {
            val talk = talk { }
            talk.controller.onTalkTapped()
            runCurrent()
            talk.controller.appClosed()
            runCurrent()
            assertFalse(talk.listening)
            assertFalse(talk.controller.uiState.value.sessionOpen)

            talk.controller.startByName("Radio")
            runCurrent()
            talk.controller.appClosed()
            runCurrent()
            assertTrue(talk.listening)
        }

    @Test
    fun `cut off, a tool that still finishes and its dropped answer don't leave Radio working for ever`() =
        // An engine may end the dropped answer itself, or only say that it was interrupted.
        listOf(true, false).forEach { end ->
            runTest {
                val talk =
                    talk { input ->
                        delay(5_000)
                        useTool("battery")
                        reply("Answer to: ${input.text}", end = end, turnId = input.turnId)
                    }
                talk.controller.onTalkTapped()
                runCurrent()
                talk.voiceIn.speak("what time does the")
                talk.voiceIn.speak("you cut me off")
                advanceTimeBy(6_000)
                assertEquals(emptyMap<String, String>(), talk.voiceOut.said)
                assertEquals(RadioPhase.LISTENING, talk.controller.uiState.value.phase, "ended: $end")
            }
        }

    @Test
    fun `cut off, only the answer he was waiting for is dropped when an engine doesn't say which turn it answers`() =
        runTest {
            val talk =
                talk { input ->
                    delay(5_000)
                    reply("Answer to: ${input.text}")
                    delay(5_000)
                    reply("Your download is done.")
                }
            talk.controller.onTalkTapped()
            runCurrent()
            talk.voiceIn.speak("what time does the")
            talk.voiceIn.speak("you cut me off")
            advanceTimeBy(11_000)
            assertEquals(listOf("Your download is done."), talk.voiceOut.said.values.toList())
        }

    @Test
    fun `cut off while an answer is spoken, a later report is still heard`() =
        runTest {
            val talk =
                talk { input ->
                    reply("Answer to: ${input.text}")
                    delay(5_000)
                    reply("Your download is done.")
                }
            talk.controller.onTalkTapped()
            runCurrent()
            talk.voiceIn.speak("what time does the")
            runCurrent()
            talk.voiceIn.speak("you cut me off")
            advanceTimeBy(6_000)
            assertEquals("Your download is done.", talk.voiceOut.said.values.last())
        }

    @Test
    fun `cut off twice, both answers are dropped`() =
        runTest {
            var turns = 0
            val talk =
                talk { input ->
                    // The first answer has begun when he says it, the second hasn't.
                    if (turns++ > 0) delay(5_000)
                    reply("Answer to: ${input.text}", end = turns > 1)
                }
            talk.controller.onTalkTapped()
            runCurrent()
            repeat(2) {
                talk.voiceIn.speak("what time does the")
                runCurrent()
                val said = talk.voiceOut.said.size
                talk.voiceIn.speak("you cut me off")
                advanceTimeBy(6_000)
                assertEquals(said, talk.voiceOut.said.size)
            }
            assertEquals(1, talk.voiceOut.said.size)
        }

    @Test
    fun `cut off, a tool that finishes with no answer after it doesn't leave Radio working for ever`() =
        runTest {
            val talk =
                talk {
                    delay(5_000)
                    useTool("battery")
                }
            talk.controller.onTalkTapped()
            runCurrent()
            talk.voiceIn.speak("what time does the")
            talk.voiceIn.speak("you cut me off")
            advanceTimeBy(6_000)
            assertEquals(RadioPhase.LISTENING, talk.controller.uiState.value.phase)

            // Without a cut, he is still waiting for the answer.
            talk.voiceIn.speak("what time does the ferry leave")
            advanceTimeBy(6_000)
            assertEquals(RadioPhase.THINKING, talk.controller.uiState.value.phase)
            talk.controller.endSession()
        }

    @Test
    fun `it shows whether he is speaking`() =
        runTest {
            val talk = talk { }
            talk.controller.startByName("Radio")
            runCurrent()
            assertFalse(talk.controller.uiState.value.heIsSpeaking)
            val turn = talk.voiceIn.start()
            runCurrent()
            assertTrue(talk.controller.uiState.value.heIsSpeaking)
            talk.voiceIn.heard(turn, "hello there", final = true)
            runCurrent()
            assertFalse(talk.controller.uiState.value.heIsSpeaking)
        }
}
