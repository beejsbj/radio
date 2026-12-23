package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.WorkRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommandEngineTests {
    private val twoNotesApps =
        """[{"package_id":"com.ex.notes.work","name":"Work Notes"},{"package_id":"com.ex.notes.home","name":"Home Notes"}]"""

    private fun fakeTools(handler: suspend (ToolCall) -> ToolResult): PhoneTools =
        object : PhoneTools {
            override val available: StateFlow<List<Tool>> = MutableStateFlow(emptyList())

            override fun call(call: ToolCall): Flow<ToolEvent> = flow { emit(ToolEvent.Finished(handler(call))) }

            override fun cancel(callId: String) {}
        }

    private fun engineWith(
        tools: PhoneTools,
        questions: Questions,
        arbiter: TouchArbiter = TouchArbiter(),
        handover: LargerModelHandover? = null,
    ): CommandEngine {
        val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES))
        return CommandEngine(
            toolsProvider = { tools },
            questionsProvider = { questions },
            providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
            touchArbiter = arbiter,
            headsetState =
                object : HeadsetState {
                    override val connected = MutableStateFlow(false)
                },
            deviceActions =
                object : DeviceActions {
                    override fun adjustVolume(mode: String) = true

                    override fun setFlashlight(on: Boolean) = true
                },
            configProvider = { cfg },
            handover = handover,
        )
    }

    @Test
    fun `two similar apps ask one question and open neither until answered`() =
        runBlocking {
            val opened = mutableListOf<String>()
            val tools =
                fakeTools { call ->
                    when (call.name) {
                        "list_apps" -> ToolResult.Done(twoNotesApps)
                        "open_app" -> {
                            opened += call.args["package_id"].toString()
                            ToolResult.Done("opened")
                        }
                        else -> ToolResult.Done("ok")
                    }
                }
            val questions = Questions()
            val engine = engineWith(tools, questions)
            val session = engine.open(SessionStart(tools, questions))
            val replies = mutableListOf<String>()
            val collectJob =
                launch {
                    session.events.collect { ev ->
                        if (ev is EngineEvent.ReplyText) replies += ev.piece
                    }
                }

            session.send(Input.SpeechStarted("t1"))
            session.send(Input.Words("t1", "Open notes", final = true, spoken = true))
            val q = withTimeout(2_000) { questions.current.first { it != null }!! }
            assertTrue(opened.isEmpty())
            assertTrue(q.text.contains("Work Notes") && q.text.contains("Home Notes"))

            // Answer using SpeechStarted flow.
            session.send(Input.SpeechStarted("t2"))
            session.send(Input.Words("t2", "Work Notes", final = true, spoken = true))
            withTimeout(2_000) {
                while (opened.isEmpty()) delay(20)
            }
            assertEquals(1, opened.size)
            assertTrue(opened[0].contains("com.ex.notes.work"))
            session.close()
            collectJob.cancel()
        }

    @Test
    fun `too big request reports handover message plainly`() =
        runBlocking {
            var handoverCalled = false
            val handover =
                object : LargerModelHandover {
                    override suspend fun handOver(request: WorkRequest): HandoverOutcome {
                        handoverCalled = true
                        return HandoverOutcome(true, "Handed to Hermes.")
                    }
                }
            val tools = fakeTools { ToolResult.Done("[]") }
            val questions = Questions()
            val engine = engineWith(tools, questions, handover = handover)
            val session = engine.open(SessionStart(tools, questions))
            val replies = mutableListOf<String>()
            val collectJob = launch { session.events.collect { if (it is EngineEvent.ReplyText) replies += it.piece } }

            session.send(
                Input.Words(
                    "t1",
                    "Write a polite three paragraph email declining dinner and also move my calendar event",
                    final = true,
                    spoken = true,
                ),
            )
            withTimeout(2_000) {
                while (replies.isEmpty()) delay(20)
            }
            assertTrue(handoverCalled)
            assertTrue(replies.any { it.contains("Handed to Hermes") })
            session.close()
            collectJob.cancel()
        }

    @Test
    fun `user touch cancels running job immediately`() =
        runBlocking {
            val arbiter = TouchArbiter(nowNs = { 10_000_000_000L })
            val tools =
                fakeTools { call ->
                    delay(5_000)
                    ToolResult.Done("[]")
                }
            val questions = Questions()
            val engine = engineWith(tools, questions, arbiter = arbiter)
            val session = engine.open(SessionStart(tools, questions))
            var cancelled = false
            val collectJob =
                launch {
                    session.events.collect { ev ->
                        if (ev is EngineEvent.JobUpdate && ev.event is JobEvent.Finished &&
                            (ev.event as JobEvent.Finished).result is JobResult.Cancelled
                        ) {
                            cancelled = true
                        }
                    }
                }

            session.send(Input.Words("t1", "Find about phone in settings", final = true, spoken = true))
            withTimeout(2_000) {
                while (!arbiter.jobActive) delay(20)
            }
            assertTrue(arbiter.onUserTouch(11_000_000_000L))
            withTimeout(2_000) {
                while (!cancelled) delay(20)
            }
            assertFalse(arbiter.jobActive)
            session.close()
            collectJob.cancel()
        }
}
