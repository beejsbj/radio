package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.Said
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ConversationStoreTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `persists and reloads entries offline`() {
        val file = File(tempDir, "radio-conversation.json")
        val store = ConversationStore(file)
        val entries =
            listOf(
                ConversationEntry("1", EntryRole.HIM, "open the clock", engineId = "command", timestampMs = 100L),
                ConversationEntry("2", EntryRole.TOOL, "open_app", toolName = "open_app", status = "Done", timestampMs = 150L),
                ConversationEntry("3", EntryRole.RADIO, "Opened the clock.", engineId = "command", timestampMs = 200L),
            )

        store.save(entries)
        val reloaded = ConversationStore(file).load()

        assertEquals(entries, reloaded)
        assertEquals(
            listOf(
                Said(Said.Who.HIM, "open the clock"),
                Said(Said.Who.RADIO, "Opened the clock."),
            ),
            reloaded.toSaidHistory(),
        )
    }

    @Test
    fun `returns empty list when file is missing or corrupt`() {
        val file = File(tempDir, "corrupt.json")
        val store = ConversationStore(file)
        assertTrue(store.load().isEmpty())

        file.writeText("{not valid json")
        assertTrue(store.load().isEmpty())
    }
}
