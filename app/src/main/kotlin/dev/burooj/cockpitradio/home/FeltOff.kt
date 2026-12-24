package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.voice.OverlapClassifier
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * "That felt off" and "you cut me off": he says something about the talking itself, not to the engine.
 *
 * Each leaves a mark with the mode, the settings and the waits, for an agent to turn into an issue. It never holds what
 * was said. #114 asks for the same mark and should use this one.
 */
object FeltOff {
    enum class Kind {
        FELT_OFF,

        /** Radio began to answer before he had finished. */
        CUT_OFF,
    }

    private val PHRASES =
        mapOf(
            Kind.FELT_OFF to setOf("that felt off", "radio that felt off", "this feels off", "that feels off"),
            Kind.CUT_OFF to
                setOf(
                    "you cut me off",
                    "you're cutting me off",
                    "you just cut me off",
                    "you keep cutting me off",
                    "stop cutting me off",
                    "don't cut me off",
                    "i'm being cut off",
                    "i was being cut off",
                    "you interrupted me",
                    "you keep interrupting me",
                    "stop interrupting me",
                    "i wasn't finished",
                    "i wasn't done",
                    "let me finish",
                ),
        )

    /** Only when that is all he said, so a sentence that happens to contain it still reaches the engine. */
    fun said(text: String): Kind? {
        val plain = OverlapClassifier.plain(text)
        return PHRASES.entries.firstOrNull { plain in it.value }?.key
    }
}

/**
 * One moment that felt wrong, without any of his words.
 *
 * @property settings names and values, such as when Radio listens for its name.
 * @property turnWaitMs from the end of his last words to Radio taking them as finished, and [turnReason] why.
 * @property answerWaitMs from then to the first word of the answer.
 */
@Serializable
data class FeltOffMark(
    val atMs: Long,
    val kind: FeltOff.Kind,
    val build: String,
    val modeId: String,
    val phase: String,
    val settings: Map<String, String> = emptyMap(),
    val turnWaitMs: Long? = null,
    val turnReason: String? = null,
    val turnPauses: Int? = null,
    val answerWaitMs: Long? = null,
)

/** The marks, one to a line, kept on the phone until an agent has read them. */
class FeltOffMarks(
    private val file: File,
) {
    @Synchronized
    fun add(mark: FeltOffMark): Result<Unit> =
        runCatching {
            file.parentFile?.mkdirs()
            // A crash may have cut the last line short; the next mark starts its own.
            val gap = if (file.isFile && file.length() > 0 && !file.readText().endsWith("\n")) "\n" else ""
            file.appendText(gap + Json.encodeToString(mark) + "\n")
        }

    /** A line cut short by a crash is skipped. */
    @Synchronized
    fun all(): List<FeltOffMark> =
        if (!file.isFile) {
            emptyList()
        } else {
            file.readLines().mapNotNull { line -> runCatching { LENIENT.decodeFromString<FeltOffMark>(line) }.getOrNull() }
        }

    private companion object {
        val LENIENT = Json { ignoreUnknownKeys = true }
    }
}
