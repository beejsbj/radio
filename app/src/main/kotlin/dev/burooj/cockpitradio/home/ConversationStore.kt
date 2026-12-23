package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.contract.Said
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private const val MAX_STORED_ENTRIES = 200
const val STATUS_RUNNING = "Running"

/** Radio closed before the tool reported back, so it can't say how it went. */
const val STATUS_UNKNOWN = "Result not seen"

@Serializable
enum class EntryRole {
    HIM,
    RADIO,
    TOOL,
    ERROR,
}

@Serializable
data class ConversationEntry(
    val id: String,
    val role: EntryRole,
    val text: String,
    val engineId: String? = null,
    val toolName: String? = null,
    val status: String? = null,
    /** For a reply cut off while it was spoken: the part he heard. Null when nothing cut it off. */
    val heard: String? = null,
    val timestampMs: Long = 0L,
)

/**
 * Local, on-device conversation history with atomic writes and no syncing.
 * Loading is fast and synchronous so the previous conversation renders immediately offline.
 */
class ConversationStore(
    private val file: File,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val lock = Any()

    fun load(): List<ConversationEntry> =
        synchronized(lock) {
            if (!file.isFile) return emptyList()
            runCatching {
                json
                    .decodeFromString<List<ConversationEntry>>(file.readText())
                    .takeLast(MAX_STORED_ENTRIES)
                    .map { if (it.status == STATUS_RUNNING) it.copy(status = STATUS_UNKNOWN) else it }
            }.getOrDefault(emptyList())
        }

    fun save(entries: List<ConversationEntry>): Result<Unit> =
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                val trimmed = entries.takeLast(MAX_STORED_ENTRIES)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(json.encodeToString(trimmed))
                if (!tmp.renameTo(file)) {
                    file.writeText(json.encodeToString(trimmed))
                    tmp.delete()
                }
                Unit
            }
        }
}

fun List<ConversationEntry>.toSaidHistory(): List<Said> =
    mapNotNull { entry ->
        when (entry.role) {
            EntryRole.HIM -> Said(Said.Who.HIM, entry.text)
            EntryRole.RADIO -> (entry.heard ?: entry.text).takeIf { it.isNotBlank() }?.let { Said(Said.Who.RADIO, it) }
            EntryRole.TOOL, EntryRole.ERROR -> null
        }
    }
