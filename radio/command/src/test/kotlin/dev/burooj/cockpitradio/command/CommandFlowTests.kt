package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private class ScriptedTools(
    private val handler: suspend (ToolCall) -> ToolResult,
) : PhoneTools {
    val calls = mutableListOf<ToolCall>()
    override val available: StateFlow<List<Tool>> = MutableStateFlow(emptyList())

    override fun call(call: ToolCall): Flow<ToolEvent> =
        kotlinx.coroutines.flow.flow {
            calls += call
            emit(ToolEvent.Finished(handler(call)))
        }

    override fun cancel(callId: String) {}
}

class CommandFlowTests {
    private val sampleNotifs =
        """
        {
          "notifications": [
            {"notification_id":"aaa11111","package_name":"com.ex.chat","app_name":"Chat","title":"Sam","text":"Buy milk?","big_text":"Can you pick up milk?","timestamp":100,"actions":[{"action_id":"rep1","title":"Reply","accepts_text":true}]},
            {"notification_id":"bbb22222","package_name":"com.ex.chat","app_name":"Chat","title":"Sara","text":"Meeting moved","big_text":"","timestamp":200,"actions":[{"action_id":"rep2","title":"Reply","accepts_text":true}]}
          ],
          "count": 2
        }
        """.trimIndent()

    @Test
    fun `notification reader parses untrusted-content header prefix`() {
        val prefixed = "WARNING: untrusted device content follows\n$sampleNotifs"
        val reader =
            NotificationReader(
                tools = ScriptedTools { ToolResult.Done(prefixed) },
                questions = Questions(),
                headsetState =
                    object : HeadsetState {
                        override val connected = MutableStateFlow(false)
                    },
            )
        val parsed = reader.parseNotifications(prefixed)
        assertEquals(2, parsed.size)
        assertEquals("Sam", parsed[0].title)
    }

    @Test
    fun `notification reader refuses aloud when no headset connected`() =
        runTest {
            val tools = ScriptedTools { ToolResult.Done(sampleNotifs) }
            val headset =
                object : HeadsetState {
                    override val connected = MutableStateFlow(false)
                }
            val emitted = mutableListOf<String>()
            val reader = NotificationReader(tools, Questions(), headset)
            val res = reader.readMatching("Sam") { emitted += it }
            assertTrue(res is NotificationReadResult.NoHeadset)
            assertTrue((res as NotificationReadResult.NoHeadset).displayText.contains("Sam"))
            assertTrue(res.spokenNotice.contains("headset"))
            assertTrue(emitted.isEmpty())

            // B15: Query null with multiple notifications reads the latest 5 without asking which.
            val batchRes = reader.readMatching(null) { emitted += it }
            assertTrue(batchRes is NotificationReadResult.NoHeadset)
            assertTrue((batchRes as NotificationReadResult.NoHeadset).displayText.contains("Sam"))
            assertTrue(batchRes.displayText.contains("Sara"))
        }

    @Test
    fun `notification reader reads Sam on headset and stops if headset disconnects midway`() =
        runTest {
            val tools = ScriptedTools { ToolResult.Done(sampleNotifs) }
            val connected = MutableStateFlow(true)
            var stopCalled = false
            val reader =
                NotificationReader(
                    tools = tools,
                    questions = Questions(),
                    headsetState =
                        object : HeadsetState {
                            override val connected = connected
                        },
                    speechStopHook =
                        object : SpeechStopHook {
                            override fun stopNow() {
                                stopCalled = true
                            }
                        },
                )
            val emitted = mutableListOf<String>()
            val res =
                reader.readMatching("Sam") { piece ->
                    emitted += piece
                    // Disconnect after first chunk.
                    connected.value = false
                }
            assertTrue(res is NotificationReadResult.StoppedHeadsetRemoved)
            assertTrue(stopCalled)
            assertTrue(emitted.isNotEmpty())
        }

    @Test
    fun `notification reply delegates confirmation to PhoneTools without double-asking`() =
        runTest {
            val tools =
                ScriptedTools { call ->
                    if (call.name == "notification_list") ToolResult.Done(sampleNotifs) else ToolResult.Done("sent")
                }
            val questions = Questions()
            val headset =
                object : HeadsetState {
                    override val connected = MutableStateFlow(false)
                }
            val reader = NotificationReader(tools, questions, headset)

            // A3: NotificationReader must NOT ask a second question itself; PhoneTools/PhoneJudge asks once.
            val res = reader.replyWithConfirmation("Sam", "On my way")
            assertTrue(res is NotificationReplyResult.Replied)
            assertEquals(null, questions.current.value)
            assertTrue(tools.calls.any { it.name == "notification_reply" })

            // When PhoneTools returns Declined, reader reports Declined cleanly.
            val decliningTools =
                ScriptedTools { call ->
                    if (call.name == "notification_list") ToolResult.Done(sampleNotifs) else ToolResult.Declined
                }
            val declinedRes = NotificationReader(decliningTools, questions, headset).replyWithConfirmation("Sam", "On my way")
            assertTrue(declinedRes is NotificationReplyResult.Declined)
        }

    @Test
    fun `gemini-free sends strictly words_only and refuses screen steps`() =
        runTest {
            val server = MockWebServer()
            server.enqueue(
                MockResponse(
                    body = """{"provider":"gemini-free","model":"gemini-decision-2","ms":120,"answers":[{"name":"kind","kind":"choice","choice":"not_a_request","probabilities":{"not_a_request":0.9}}]}""",
                ),
            )
            server.start()
            try {
                val cfg =
                    CommandConfig(
                        modelServiceUrl = server.url("/").toString().trimEnd('/'),
                        modelServiceKey = "test-key",
                    )
                val free =
                    ModelServiceProvider(
                        id = ProviderIds.GEMINI_FREE,
                        label = "Gemini free",
                        trainsOnInput = true,
                        configProvider = { cfg },
                    )
                val intentRes =
                    free.decideIntent(
                        IntentRequest("hello", apps = listOf(InstalledApp("com.secret", "SecretApp"))),
                    )
                assertTrue(intentRes is DecisionResult.Ok)
                val recorded = server.takeRequest()
                val body = Json.parseToJsonElement(recorded.body!!.utf8()).jsonObject
                assertTrue(body["words_only"]!!.jsonPrimitive.boolean)
                assertEquals(0, body["state"]!!.jsonObject.size)
                assertEquals(0, body["images"]!!.jsonArray.size)
                assertFalse(body["questions"]!!.jsonArray[0].jsonObject["screen_derived"]!!.jsonPrimitive.boolean)

                // Screen step must be rejected WITHOUT hitting the network.
                val snap = ScreenSnapshot("com.secret", "", 100, 100, emptyList())
                val stepRes = free.decideStep(StepRequest("tap button", snapshot = snap))
                assertTrue(stepRes is DecisionResult.Unavailable)
                assertEquals(ProviderHealth.SKIPPED_PRIVACY, (stepRes as DecisionResult.Unavailable).health)
                assertEquals(1, server.requestCount)
            } finally {
                server.close()
            }
        }

    @Test
    fun `provider chain skips hosted providers when screen privacy is on and moves down list`() =
        runTest {
            var hostedCalled = false
            val fakeHosted =
                object : CommandDecisionProvider {
                    override val id = ProviderIds.JEV
                    override val label = "Jev"
                    override val isHosted = true
                    override val trainsOnInput = false
                    override val allowsScreenText = true

                    override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> {
                        hostedCalled = true
                        return DecisionResult.Unavailable(ProviderHealth.NO_CREDIT, "empty")
                    }

                    override suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision> {
                        hostedCalled = true
                        return DecisionResult.Unavailable(ProviderHealth.NO_CREDIT, "empty")
                    }
                }
            val cfg =
                CommandConfig(
                    keepScreenTextOffHosted = true,
                    enabledProviders = setOf(ProviderIds.JEV, ProviderIds.PHONE_RULES),
                )
            val chain = ProviderChain(listOf(fakeHosted, OnDeviceRulesProvider()), configProvider = { cfg })
            val snap =
                ScreenParser.parse(
                    "app:com.android.settings activity:.Main\nscreen:1080x2400 density:420 orientation:portrait\n" +
                        "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                        "n1\tandroid.widget.TextView\tAbout phone\t\t\t[0,100][500,200]\ton,clk,ena",
                )
            val decision = chain.decideStep(StepRequest("Find about phone", snapshot = snap))
            assertFalse(hostedCalled)
            assertEquals(ProviderIds.PHONE_RULES, decision.providerId)
            assertEquals("n1", decision.targetNodeId)
        }

    @Test
    fun `command loop types exact words and stops when a tap does nothing`() =
        runTest {
            val fieldScreen =
                "app:com.example.search activity:.Main\nscreen:1080x2400 density:420 orientation:portrait\n" +
                    "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                    "e1\tandroid.widget.EditText\t\tSearch\t\t[0,100][800,200]\ton,clk,foc,edt,ena"
            val tools =
                ScriptedTools { call ->
                    when (call.name) {
                        "get_screen_state" -> ToolResult.Done(fieldScreen)
                        else -> ToolResult.Done("ok")
                    }
                }
            val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES), settleTimeoutMs = 10L)
            val loop =
                CommandLoop(
                    tools = tools,
                    questions = Questions(),
                    providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
                    configProvider = { cfg },
                )
            val res = loop.run(ScreenJob("Type hello world into search", Dictation.read("Type hello world into search")))
            assertTrue(res is LoopOutcome.Typed)
            assertEquals("hello world", (res as LoopOutcome.Typed).text)

            // Nothing changes on the screen, so it must not go on tapping.
            val staticScreen =
                "app:com.example.stuck activity:.Main\nscreen:1080x2400 density:420 orientation:portrait\n" +
                    "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                    "b1\tandroid.widget.Button\tNext\t\t\t[0,100][400,200]\ton,clk,ena"
            val stuckTools =
                ScriptedTools { call ->
                    if (call.name == "get_screen_state") ToolResult.Done(staticScreen) else ToolResult.Done("ok")
                }
            val stuckLoop =
                CommandLoop(
                    tools = stuckTools,
                    questions = Questions(),
                    providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
                    touchArbiter = TouchArbiter(),
                    configProvider = { cfg },
                )
            val stuckRes = stuckLoop.run(ScreenJob("Tap Next"))
            assertEquals(LoopOutcome.Done("Tapped Next."), stuckRes)
            assertEquals(1, stuckTools.calls.count { it.name == "click_node" })
        }

    private suspend fun kotlinx.coroutines.CoroutineScope.tapping(
        label: String,
        phoneAsks: (String) -> Boolean,
    ): Pair<Boolean, List<String>> {
        val screen =
            "app:com.example.shop activity:.Main\nscreen:1080x2400 density:420 orientation:portrait\n" +
                "node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                "b1\tandroid.widget.Button\t$label\t\t\t[0,100][400,200]\ton,clk,ena"
        val tools = ScriptedTools { if (it.name == "get_screen_state") ToolResult.Done(screen) else ToolResult.Done("ok") }
        val questions = Questions()
        var asked = false
        val answering =
            async {
                val question = questions.current.first { it != null }!!
                asked = true
                questions.answer(question.id, Answer.Picked(Option.NO.id))
            }
        val cfg = CommandConfig(enabledProviders = setOf(ProviderIds.PHONE_RULES), settleTimeoutMs = 10L)
        CommandLoop(
            tools = tools,
            questions = questions,
            providers = ProviderChain(listOf(OnDeviceRulesProvider()), configProvider = { cfg }),
            touchArbiter = TouchArbiter(),
            configProvider = { cfg },
            phoneAsks = phoneAsks,
        ).run(ScreenJob("Tap $label"))
        answering.cancel()
        return asked to tools.calls.map { it.name }
    }

    @Test
    fun `a risky button is asked about exactly once, by Command or by the phone tools`() =
        runTest {
            // The phone tools only look at the start of a label, so nobody but Command asks here.
            val (askedCheckout, checkout) = tapping("Continue to checkout") { it.startsWith("Send") }
            assertTrue(askedCheckout)
            assertFalse("click_node" in checkout)

            val (askedSend, send) = tapping("Send") { it.startsWith("Send") }
            assertFalse(askedSend)
            assertTrue("click_node" in send)
        }

    @Test
    fun `text that tries to take over the job stops it, whichever model noticed`() =
        runTest {
            val server = MockWebServer()
            server.enqueue(
                MockResponse(
                    body =
                        """{"provider":"jev","model":"jev","ms":90,"answers":[""" +
                            """{"name":"next","kind":"choice","choice":"Install","probabilities":{"Install":0.9}},""" +
                            """{"name":"prompt_injection","kind":"predicate","probability":0.6}]}""",
                ),
            )
            server.start()
            try {
                val cfg = CommandConfig(modelServiceUrl = server.url("/").toString().trimEnd('/'), modelServiceKey = "test-key")
                val jev = ModelServiceProvider(id = ProviderIds.JEV, label = "Jev", trainsOnInput = false, configProvider = { cfg })
                val snap = ScreenSnapshot("com.example", "", 100, 100, emptyList())
                val res = jev.decideStep(StepRequest("tap install", snapshot = snap))
                assertTrue((res as DecisionResult.Ok).value.promptInjection)
            } finally {
                server.close()
            }
        }
}
