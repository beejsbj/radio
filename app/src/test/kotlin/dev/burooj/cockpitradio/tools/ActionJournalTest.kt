package dev.burooj.cockpitradio.tools

import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.ToolResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ActionJournalTest {
    @TempDir
    lateinit var folder: File

    private val file get() = File(folder, "actions.jsonl")

    @Test
    fun `an ending survives a restart`() {
        ActionJournal(file).apply {
            began("a", "print")
            ended("a", "print", ToolResult.Done("sent"))
        }
        assertEquals(ToolResult.Done("sent"), ActionJournal(file).find("a")?.result)
    }

    @Test
    fun `an action the app died in is unclear`() {
        ActionJournal(file).began("a", "print")
        file.appendText("{\"id\":\"a\",\"finge")

        val result = ActionJournal(file).find("a")?.result as ToolResult.Failed

        assertEquals(Failure.Kind.UNCLEAR, result.failure.kind)
    }

    @Test
    fun `a forgotten ID stays forgotten`() {
        ActionJournal(file).apply {
            began("a", "print")
            forget("a")
        }
        assertNull(ActionJournal(file).find("a"))
    }
}
