package dev.burooj.cockpitradio.tools

import android.content.Context
import com.danielealbano.androidremotecontrolmcp.data.model.ServerConfig
import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.services.mcp.McpToolRegistration
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The way from an engine's call to the judge and back. */
class ToolCatalogueTest {
    @TempDir
    lateinit var folder: File

    private val questions = Questions()
    private var taps = 0
    private val heard = mutableListOf<CallerKnows>()

    private val tool =
        RegisteredPhoneTool("click_node", "", ToolSchema()) {
            taps++
            CallToolResult(listOf(TextContent("ok")))
        }

    @BeforeEach
    fun allowEverything() {
        mockkStatic(::allowedTools, ::permissionChanges)
        every { allowedTools(any(), any()) } returns ToolPermissionsConfig()
        every { permissionChanges(any()) } returns flowOf(Unit)
    }

    @AfterEach
    fun forget() = unmockkAll()

    /** Asks about whatever nobody vouches for, as the real one does. */
    private val judge =
        mockk<PhoneJudge> {
            coEvery { judge(any(), any(), any()) } answers {
                val knows = thirdArg<CallerKnows>()
                heard += knows
                if (knows.harmless == false) Verdict.Ask("Tap it?", "it", tapped = "Zorble") else Verdict.Free
            }
        }

    private fun catalogue(): ToolCatalogue {
        lateinit var gate: ToolGate
        val registration =
            mockk<McpToolRegistration> {
                every { this@mockk.gate = any() } answers { gate = firstArg() }
                every { registerAll(any(), any(), any(), any(), any()) } answers { gate.guard(tool) }
            }
        return ToolCatalogue(
            context = mockk<Context> { every { noBackupFilesDir } returns folder },
            io = Dispatchers.Default,
            registration = registration,
            settings = mockk<SettingsRepository> { every { serverConfig } returns flowOf(ServerConfig()) },
            serverLog = mockk(relaxed = true),
            shell = mockk(relaxed = true),
            questions = questions,
            judge = judge,
        )
    }

    private fun call(knows: CallerKnows) = ToolCall("call-${heard.size}", "click_node", JsonObject(emptyMap()), knows)

    @Test
    fun `what an engine knows about its call gets to the judge, and a tap nobody vouches for waits for his yes`() =
        runBlocking {
            val tools = catalogue()
            for (answer in listOf(Option.NO, Option.YES)) {
                val result = async { tools.result(call(CallerKnows(harmless = false, whom = "Tom"))) }
                val question = withTimeout(10_000) { questions.current.filterNotNull().first() }
                assertEquals(0, taps)
                questions.answer(question.id, Answer.Picked(answer.id))
                val done = result.await()
                assertEquals(if (answer == Option.YES) ToolResult.Done("ok", tapped = "Zorble") else ToolResult.Declined, done)
            }
            assertEquals(1, taps)
            assertEquals(setOf(CallerKnows(harmless = false, whom = "Tom")), heard.toSet())
        }

    @Test
    fun `a tap somebody vouches for goes ahead`() =
        runBlocking {
            val tools = catalogue()
            assertEquals(ToolResult.Done("ok"), withTimeout(10_000) { tools.result(call(CallerKnows(harmless = true))) })
            assertEquals(listOf(CallerKnows(harmless = true)), heard)
            assertNull(questions.current.value)
        }
}
