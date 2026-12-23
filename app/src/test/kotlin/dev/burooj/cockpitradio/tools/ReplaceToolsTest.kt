package dev.burooj.cockpitradio.tools

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReplaceToolsTest {
    private fun server(vararg tools: Pair<String, String>) =
        Server(
            Implementation(name = "test", version = "1"),
            ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        ).apply { tools.forEach { (name, description) -> addTool(name, description) { CallToolResult(emptyList()) } } }

    @Test
    fun `takes tools away, brings them back and renews changed ones`() {
        val server = server("tap" to "a", "notification_list" to "a", "camera" to "with sound")
        val fresh = server("tap" to "a", "camera" to "without sound", "sms" to "a").tools

        server.replaceTools(fresh)

        assertEquals(fresh.keys, server.tools.keys)
        assertEquals("without sound", server.tools["camera"]?.tool?.description)
    }
}
