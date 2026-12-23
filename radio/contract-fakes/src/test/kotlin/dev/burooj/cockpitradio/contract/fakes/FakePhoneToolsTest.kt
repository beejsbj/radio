package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FakePhoneToolsTest {
    private val questions = Questions()

    private fun TestScope.tools(vararg tools: FakeTool) = FakePhoneTools(questions, tools.toList(), backgroundScope)

    private fun call(
        id: String,
        name: String,
        arg: String = "",
    ) = ToolCall(id, name, JsonObject(mapOf("arg" to JsonPrimitive(arg))))

    private fun ToolResult.kind() = (this as ToolResult.Failed).failure.kind

    @Test
    fun `output comes before the result, and one call ID acts once`() =
        runTest {
            val tools =
                tools(
                    FakeTool("shell") { _, output ->
                        output("one ")
                        output("two")
                        ToolResult.Done("one two")
                    },
                )
            val expected =
                listOf(ToolEvent.Output("one "), ToolEvent.Output("two"), ToolEvent.Finished(ToolResult.Done("one two")))

            assertEquals(expected, tools.call(call("1", "shell")).toList())
            assertEquals(expected, tools.call(call("1", "shell")).toList())
            assertEquals(1, tools.acted.size)
            assertEquals(Failure.Kind.BAD_REQUEST, tools.result(call("1", "shell", "other")).kind())
        }

    @Test
    fun `cancelling says whether it may have acted, and ceasing to listen cancels nothing`() =
        runTest {
            val finish = CompletableDeferred<ToolResult>()
            val tools = tools(FakeTool("slow") { _, _ -> finish.await() }, FakeTool("send", asksFirst = "Send?"))

            val asking = async { tools.result(call("1", "send")) }
            runCurrent()
            tools.cancel("1")
            assertEquals(ToolResult.Cancelled(mayHaveActed = false), asking.await())
            runCurrent()
            assertNull(questions.current.value)

            val slow = async { tools.result(call("2", "slow")) }
            runCurrent()
            tools.cancel("2")
            assertEquals(ToolResult.Cancelled(mayHaveActed = true), slow.await())

            val listener = launch { tools.result(call("3", "slow")) }
            runCurrent()
            listener.cancel()
            finish.complete(ToolResult.Done("done"))
            assertEquals(ToolResult.Done("done"), tools.result(call("3", "slow")))
        }

    @Test
    fun `a tool taken away can't be called`() =
        runTest {
            val tools = tools(FakeTool("notifications"))
            tools.available.value = emptyList()

            assertEquals(Failure.Kind.NOT_FOUND, tools.result(call("1", "notifications")).kind())
        }
}
