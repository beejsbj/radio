package dev.burooj.cockpitradio.tools

import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.ToolResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Remembers which actions began and how they ended, on disk, so that a call ID acts once even when the app dies midway.
 * An action that began and has no ending may have happened: [Failure.Kind.UNCLEAR].
 *
 * Arguments are kept only as a hash. Results are shortened, and pictures left out. The last [MOST_KEPT] actions are
 * remembered, the older ones among them without their text.
 */
internal class ActionJournal(
    private val file: File,
) {
    class Entry(
        val fingerprint: String,
        val result: ToolResult,
    )

    /** One line of the file; the last line of an ID counts. */
    @Serializable
    private data class Line(
        val id: String,
        val fingerprint: String,
        val end: End? = null,
        val forgotten: Boolean = false,
    )

    @Serializable
    private data class End(
        val how: How,
        val text: String = "",
        val kind: Failure.Kind? = null,
        val mayHaveActed: Boolean = false,
    )

    private enum class How { DONE, FAILED, DECLINED, CANCELLED }

    private val lines: LinkedHashMap<String, Line> by lazy(::load)
    private var written = 0

    @Synchronized
    fun find(id: String): Entry? = lines[id]?.let { Entry(it.fingerprint, it.end.toResult()) }

    /** Returns once it is safely on disk. Call it right before acting. */
    @Synchronized
    fun began(
        id: String,
        fingerprint: String,
    ) = write(Line(id, fingerprint))

    @Synchronized
    fun ended(
        id: String,
        fingerprint: String,
        result: ToolResult,
    ) = write(Line(id, fingerprint, result.toEnd()))

    /** Nothing was done, and the ID may be used again. */
    @Synchronized
    fun forget(id: String) {
        val line = lines[id] ?: return
        write(line.copy(forgotten = true))
    }

    private fun write(line: Line) {
        keep(lines, line)
        if (++written > COMPACT_AFTER) {
            compact(lines)
            written = 0
        } else {
            append(file, listOf(line), append = true)
        }
    }

    private fun load(): LinkedHashMap<String, Line> {
        val found = LinkedHashMap<String, Line>()
        if (file.exists()) {
            file.forEachLine { text ->
                try {
                    keep(found, Json.decodeFromString<Line>(text))
                } catch (_: SerializationException) {
                    // The line the app died in
                }
            }
            compact(found)
        }
        return found
    }

    private fun keep(
        into: LinkedHashMap<String, Line>,
        line: Line,
    ) {
        into.remove(line.id)
        if (!line.forgotten) into[line.id] = line
        while (into.size > MOST_KEPT) into.remove(into.keys.first())
    }

    private fun compact(all: LinkedHashMap<String, Line>) {
        all.values.take((all.size - MOST_WITH_TEXT).coerceAtLeast(0)).forEach { line ->
            if (line.end?.how == How.DONE) all[line.id] = line.copy(end = line.end.copy(text = TEXT_GONE))
        }
        val fresh = File(file.path + ".new")
        append(fresh, all.values, append = false)
        fresh.renameTo(file)
    }

    private fun append(
        to: File,
        all: Collection<Line>,
        append: Boolean,
    ) {
        to.parentFile?.mkdirs()
        FileOutputStream(to, append).use { out ->
            all.forEach { out.write((Json.encodeToString(it) + "\n").toByteArray()) }
            out.fd.sync()
        }
    }

    private fun ToolResult.toEnd() =
        when (this) {
            is ToolResult.Done -> End(How.DONE, if (text.length > MOST_TEXT) text.take(MOST_TEXT) + "…" else text)
            is ToolResult.Failed -> End(How.FAILED, failure.message.take(MOST_TEXT), failure.kind)
            ToolResult.Declined -> End(How.DECLINED)
            is ToolResult.Cancelled -> End(How.CANCELLED, mayHaveActed = mayHaveActed)
        }

    private fun End?.toResult(): ToolResult =
        when (this?.how) {
            null -> ToolResult.Failed(Failure(Failure.Kind.UNCLEAR, "Radio stopped in the middle of this, so it may have happened"))
            How.DONE -> ToolResult.Done(text)
            How.FAILED -> ToolResult.Failed(Failure(kind ?: Failure.Kind.OTHER, text))
            How.DECLINED -> ToolResult.Declined
            How.CANCELLED -> ToolResult.Cancelled(mayHaveActed)
        }

    private companion object {
        const val MOST_KEPT = 20_000
        const val MOST_WITH_TEXT = 1_000
        const val TEXT_GONE = "This was done before. What it answered is no longer kept."
        const val COMPACT_AFTER = 2_000
        const val MOST_TEXT = 4_000
    }
}
