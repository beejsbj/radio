package dev.burooj.cockpitradio.tools

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ToolRunnerTest {
    @TempDir
    lateinit var folder: File

    private val questions = Questions()
    private val acted = mutableListOf<JsonObject>()
    private var target = "Send at 100"
    private var asks = true

    private fun TestScope.runner() =
        ToolRunner(backgroundScope, ActionJournal(File(folder, "actions")), questions) { _, _ ->
            if (asks) Verdict.Ask("Send?", target) else Verdict.Free
        }

    private fun tool(
        name: String = "tap",
        takes: List<String> = emptyList(),
        act: suspend () -> Unit = {},
    ) = RegisteredPhoneTool(name, "", ToolSchema(properties = buildJsonObject { takes.forEach { put(it, "") } })) {
        acted += it.arguments ?: JsonObject(emptyMap())
        act()
        CallToolResult(listOf(TextContent("ok")))
    }

    private fun request(
        id: String? = "one",
        tool: RegisteredPhoneTool = tool(),
        arguments: JsonObject = JsonObject(emptyMap()),
        fromOutside: Boolean = false,
    ) = ToolRunner.Request(id, tool, arguments, fromOutside, answerWithinMs = 45_000L.takeIf { fromOutside })

    private suspend fun answer(option: Option) {
        questions.answer(
            questions.current
                .filterNotNull()
                .first()
                .id,
            Answer.Picked(option.id),
        )
    }

    private fun failure(result: ToolResult) = (result as ToolResult.Failed).failure.kind

    @Test
    fun `two calls with one ID act once, also after a restart`() =
        runTest {
            asks = false
            val runner = runner()
            val both = List(2) { async { runner.run(request()).result } }.map { it.await() }

            assertEquals(listOf(ToolResult.Done("ok"), ToolResult.Done("ok")), both)
            assertEquals(ToolResult.Done("ok"), runner().run(request()).result)
            assertEquals(1, acted.size)
        }

    @Test
    fun `an ID used for something else is refused`() =
        runTest {
            asks = false
            val runner = runner()
            runner.run(request())
            val other = runner.run(request(arguments = JsonObject(mapOf("x" to JsonPrimitive(1)))))

            assertEquals(Failure.Kind.BAD_REQUEST, failure(other.result))
            assertEquals(1, acted.size)
        }

    @Test
    fun `an action the app died in is unclear, and isn't repeated`() =
        runTest {
            asks = false
            val request = request()
            ActionJournal(File(folder, "actions")).began("one", request.fingerprint)

            assertEquals(Failure.Kind.UNCLEAR, failure(runner().run(request).result))
            assertTrue(acted.isEmpty())
        }

    @Test
    fun `waits for the yes, which fills in confirm`() =
        runTest {
            val result = async { runner().run(request(tool = tool(takes = listOf("confirm")), fromOutside = true)).result }
            runCurrent()
            assertTrue(acted.isEmpty())
            answer(Option.YES)

            assertEquals(ToolResult.Done("ok"), result.await())
            assertEquals(JsonPrimitive(true), acted.single()["confirm"])
        }

    @Test
    fun `a no does nothing`() =
        runTest {
            val result = async { runner().run(request()).result }
            answer(Option.NO)

            assertEquals(ToolResult.Declined, result.await())
            assertTrue(acted.isEmpty())
        }

    @Test
    fun `silence is a no for an outside caller, who may try again`() =
        runTest {
            val runner = runner()
            assertTrue(runner.run(request(fromOutside = true)).forClient().isError == true)
            assertNull(questions.current.value)
            assertTrue(acted.isEmpty())

            val again = async { runner.run(request(fromOutside = true)).result }
            answer(Option.YES)
            assertEquals(ToolResult.Done("ok"), again.await())
        }

    @Test
    fun `a target that changed after the yes gets no tap`() =
        runTest {
            val result = async { runner().run(request()).result }
            questions.current.filterNotNull().first()
            target = "Send at 300"
            answer(Option.YES)

            assertEquals(Failure.Kind.CHANGED, failure(result.await()))
            assertTrue(acted.isEmpty())
        }

    @Test
    fun `cancelling withdraws the question`() =
        runTest {
            val runner = runner()
            val result = async { runner.run(request()).result }
            questions.current.filterNotNull().first()
            runner.cancel("one")

            assertEquals(ToolResult.Cancelled(mayHaveActed = false), result.await())
            runCurrent()
            assertNull(questions.current.value)
        }

    @Test
    fun `cancelling stops a running tool`() =
        runTest {
            asks = false
            var stopped = false
            val runner = runner()
            val slow =
                tool {
                    try {
                        awaitCancellation()
                    } finally {
                        stopped = true
                    }
                }
            val result = async { runner.run(request(tool = slow)).result }
            runCurrent()
            runner.cancel("one")
            runCurrent()

            assertEquals(ToolResult.Cancelled(mayHaveActed = true), result.await())
            assertTrue(stopped)
        }

    @Test
    fun `an outside caller that goes away takes its question with it`() =
        runTest {
            val runner = runner()
            val caller = launch { runner.run(request(id = null, fromOutside = true)) }
            questions.current.filterNotNull().first()
            caller.cancel()
            runCurrent()

            assertNull(questions.current.value)
            assertTrue(acted.isEmpty())
        }
}
