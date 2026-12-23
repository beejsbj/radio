package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Regression tests for orchestrator review findings A1, A4, A6, A7, A9, A11, A12 (plus B15).
 */
class CommandReviewRegressionTests {
    private fun fakeTools(
        onCancel: (String) -> Unit = {},
        handler: suspend (ToolCall) -> ToolResult,
    ): PhoneTools =
        object : PhoneTools {
            override val available: StateFlow<List<Tool>> = MutableStateFlow(emptyList())

            override fun call(call: ToolCall): Flow<ToolEvent> = flow { emit(ToolEvent.Finished(handler(call))) }

            override fun cancel(callId: String) = onCancel(callId)
        }

    // A1: Spoken yes/no must NOT substring-match "yesterday" as Yes or "I don't know" as No;
    // two matching options must produce NO pick.
    @Test
    fun `A1 yesterday does not answer yes and i dont know does not answer no`() =
        runBlocking {
            val questions = Questions()
            val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES))
            val engine =
                CommandEngine(
                    toolsProvider = { fakeTools { ToolResult.Done("[]") } },
                    questionsProvider = { questions },
                    providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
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
                )
            val session = engine.open(SessionStart(fakeTools { ToolResult.Done("[]") }, questions))
            val waitQ = async { questions.confirm("Reply to Sam?") }
            val q = withTimeout(2_000) { questions.current.first { it != null }!! }

            session.send(Input.SpeechStarted("t1"))
            session.send(Input.Words("t1", "yesterday", final = true, spoken = true))
            delay(150)
            assertEquals(q.id, questions.current.value?.id, "'yesterday' must NOT confirm YES")

            session.send(Input.SpeechStarted("t2"))
            session.send(Input.Words("t2", "I don't know", final = true, spoken = true))
            delay(150)
            assertEquals(q.id, questions.current.value?.id, "'I don't know' must NOT answer NO")

            // Exact "yes" works.
            session.send(Input.SpeechStarted("t3"))
            session.send(Input.Words("t3", "yes", final = true, spoken = true))
            assertTrue(withTimeout(2_000) { waitQ.await() })
            session.close()
        }

    // A1: Two matching option labels -> no pick.
    @Test
    fun `A1 ambiguous utterance matching two options picks neither`() =
        runBlocking {
            val questions = Questions()
            val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES))
            val engine =
                CommandEngine(
                    toolsProvider = { fakeTools { ToolResult.Done("[]") } },
                    questionsProvider = { questions },
                    providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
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
                )
            val session = engine.open(SessionStart(fakeTools { ToolResult.Done("[]") }, questions))
            val waitQ =
                async {
                    questions.ask(
                        "Which app?",
                        options = listOf(Option("a", "Work Notes"), Option("b", "Home Notes")),
                        freeText = false,
                    )
                }
            val q = withTimeout(2_000) { questions.current.first { it != null }!! }

            session.send(Input.SpeechStarted("t1"))
            session.send(Input.Words("t1", "Work Notes or Home Notes", final = true, spoken = true))
            delay(150)
            assertEquals(q.id, questions.current.value?.id, "Ambiguous match of two options must pick neither")

            session.send(Input.SpeechStarted("t2"))
            session.send(Input.Words("t2", "work notes", final = true, spoken = true))
            val answer = withTimeout(2_000) { waitQ.await() }
            assertEquals(Answer.Picked("a"), answer)
            session.close()
        }

    // A4: Touches while a question is open or on Radio's own window must NOT stop the job.
    @Test
    fun `A4 touch arbiter ignores touches during open question or own window`() {
        var now = 5_000_000_000L
        var questionOpen = true
        var inOwnWindow = false
        val arbiter =
            TouchArbiter(
                nowNs = { now },
                shouldIgnoreTouch = { questionOpen || inOwnWindow },
            )
        var stopped = 0
        arbiter.addListener { stopped++ }

        val tok = arbiter.beginJob()
        assertFalse(arbiter.onUserTouch(now, "outside"))
        assertEquals(0, stopped)
        assertTrue(arbiter.jobActive)

        questionOpen = false
        inOwnWindow = true
        assertFalse(arbiter.onUserTouch(now, "outside"))
        assertEquals(0, stopped)
        assertTrue(arbiter.jobActive)

        inOwnWindow = false
        assertTrue(arbiter.onUserTouch(now, "outside"))
        assertEquals(1, stopped)
        assertFalse(arbiter.jobActive)
        arbiter.endJob(tok)
    }

    // A6: An old cancelled job calling endJob(oldToken) must NOT clear a newer job's touch protection.
    @Test
    fun `A6 stale job endJob does not deactivate newer job`() {
        val arbiter = TouchArbiter()
        val oldToken = arbiter.beginJob()
        val newToken = arbiter.beginJob()

        arbiter.endJob(oldToken)
        assertTrue(arbiter.jobActive, "Old job finishing must NOT clear newer job's touch guard")

        arbiter.endJob(newToken)
        assertFalse(arbiter.jobActive)
    }

    // A7: Stopping or touching cancels the in-flight PhoneTools callId.
    @Test
    fun `A7 stop cancels in-flight PhoneTools call`() =
        runBlocking {
            val cancelledIds = mutableListOf<String>()
            val started = CompletableDeferred<String>()
            val tools =
                fakeTools(onCancel = { cancelledIds += it }) { call ->
                    if (call.name == "get_screen_state") {
                        started.complete(call.callId)
                        delay(10_000)
                    }
                    ToolResult.Done("[]")
                }
            val questions = Questions()
            val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES))
            val engine =
                CommandEngine(
                    toolsProvider = { tools },
                    questionsProvider = { questions },
                    providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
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
                )
            val session = engine.open(SessionStart(tools, questions))
            session.send(Input.Words("t1", "Find about phone in settings", final = true, spoken = true))
            val inFlightId = withTimeout(2_000) { started.await() }

            session.send(Input.Words("t2", "stop", final = true, spoken = true))
            withTimeout(2_000) {
                while (cancelledIds.isEmpty()) delay(20)
            }
            assertTrue(inFlightId in cancelledIds, "In-flight tool call $inFlightId must be cancelled on stop")
            session.close()
        }

    // A9: Offline model service puts ALL model-service providers on cooldown together.
    @Test
    fun `A9 offline model service cools down all hosted model service providers together`() =
        runBlocking {
            var now = 1_000L
            val calls = mutableListOf<String>()
            fun offlineHosted(id: String) =
                object : CommandDecisionProvider {
                    override val id = id
                    override val label = id
                    override val isHosted = true
                    override val trainsOnInput = false
                    override val allowsScreenText = true

                    override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> {
                        calls += id
                        return DecisionResult.Unavailable(ProviderHealth.OFFLINE, "model service unreachable")
                    }

                    override suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision> {
                        calls += id
                        return DecisionResult.Unavailable(ProviderHealth.OFFLINE, "model service unreachable")
                    }
                }
            val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.GEMINI_PAID, ProviderIds.JEV, ProviderIds.PHONE_RULES))
            val chain =
                ProviderChain(
                    providers = listOf(offlineHosted(ProviderIds.GEMINI_PAID), offlineHosted(ProviderIds.JEV), OnDeviceRulesProvider()),
                    configProvider = { cfg },
                    clockMs = { now },
                )
            // Step 1: hits GEMINI_PAID (gets OFFLINE), skips JEV immediately!
            chain.decideIntent(IntentRequest("check weather"))
            assertEquals(listOf(ProviderIds.GEMINI_PAID), calls, "Second model-service provider must be skipped while offline")

            // Step 2 (10 s later): still on cooldown -> calls neither!
            now += 10_000L
            chain.decideIntent(IntentRequest("check weather"))
            assertEquals(listOf(ProviderIds.GEMINI_PAID), calls, "Must stay on cooldown for ~60s")
        }

    // A11: ASK uses Questions.ask(freeText=true) and continues with original request + answer.
    @Test
    fun `A11 ask opens freeText question and continues with original request plus answer`() =
        runBlocking {
            val seenUtterances = mutableListOf<String>()
            val askingProvider =
                object : CommandDecisionProvider {
                    override val id = "ask-test"
                    override val label = "AskTest"
                    override val isHosted = false
                    override val trainsOnInput = false
                    override val allowsScreenText = true

                    override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> {
                        seenUtterances += request.utterance
                        return if (seenUtterances.size == 1) {
                            DecisionResult.Ok(
                                IntentDecision(IntentDecision.Kind.ASK, question = "Which app?", providerId = id, providerLabel = label),
                            )
                        } else {
                            DecisionResult.Ok(
                                IntentDecision(IntentDecision.Kind.TOO_BIG, reason = "continued", providerId = id, providerLabel = label),
                            )
                        }
                    }

                    override suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision> =
                        DecisionResult.Unavailable(ProviderHealth.DISABLED, "unused")
                }
            val cfg = CommandConfig(enabledProviders = setOf("ask-test"))
            val questions = Questions()
            val tools = fakeTools { ToolResult.Done("[]") }
            val engine =
                CommandEngine(
                    toolsProvider = { tools },
                    questionsProvider = { questions },
                    providers = ProviderChain(listOf(askingProvider), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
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
                )
            val session = engine.open(SessionStart(tools, questions))
            session.send(Input.Words("t1", "Open that thing", final = true, spoken = true))
            val q = withTimeout(2_000) { questions.current.first { it != null }!! }
            assertTrue(q.freeText)

            session.send(Input.SpeechStarted("t2"))
            session.send(Input.Words("t2", "the clock", final = true, spoken = true))
            withTimeout(2_000) {
                while (seenUtterances.size < 2) delay(20)
            }
            assertTrue(seenUtterances[1].contains("Open that thing"))
            assertTrue(seenUtterances[1].contains("the clock"))
            session.close()
        }

    // A12: Lowercase number words in alarm and volume.
    @Test
    fun `A12 instant commands parse lowercase number words for alarm and volume`() {
        assertEquals(InstantCommand.SetAlarm(7, 30), InstantCommands.match("wake me up at seven thirty"))
        assertEquals(InstantCommand.SetAlarm(6, 15), InstantCommands.match("set an alarm for quarter past six in the morning"))
        assertEquals(InstantCommand.Volume("50"), InstantCommands.match("volume to fifty percent"))
        assertEquals(InstantCommand.Volume("down"), InstantCommands.match("it's too loud"))
        assertEquals(InstantCommand.SetTimer(600), InstantCommands.match("start a ten minute timer"))
    }
}
