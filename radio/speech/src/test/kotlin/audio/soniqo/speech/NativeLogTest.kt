package audio.soniqo.speech

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * T-282: the native bridge must not write message text to logcat. Every pipeline event used to log its
 * first 60 characters (`text='%.60s'`) at INFO, so each transcript and reply reached production logs.
 *
 * The bridge's C++ is copied from soniqo (UPSTREAM.md) and is not compiled by this build, so this test
 * reads the sources. It fails on any LOG call whose arguments name event text or a truncated `%.<n>s`,
 * and checks that the event log line keeps its type, text length, audio size and timings.
 */
class NativeLogTest {
    private val cppDir = File("src/main/cpp")

    private class LogCall(val where: String, val format: String, val args: String)

    private val stringLiteral = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    // Event text in a call's arguments: `.text`, `text.c_str()`, `transcript` or `reply`. `.text.size()`
    // and `.text.length()` pass, since they log only a length.
    private val textArgument = Regex(
        """\.text(?!\s*\.(size|length)\(\))\b|\btext\.c_str|\btranscript|\breply""",
        RegexOption.IGNORE_CASE,
    )

    // A precision on a string conversion, such as `%.60s`, cuts user text down to a prefix.
    private val truncatedString = Regex("""%\.\d+s""")

    private fun logCalls(): List<LogCall> {
        check(cppDir.isDirectory) { "missing ${cppDir.absolutePath}" }
        val calls = mutableListOf<LogCall>()
        val start = Regex("""\b(LOG[A-Z]*|__android_log_print)\(""")
        val sources = cppDir.listFiles { f -> f.name.endsWith(".cpp") || f.name.endsWith(".h") }!!
        for (file in sources.sortedBy { it.name }) {
            val source = file.readText()
            for (m in start.findAll(source)) {
                val lineStart = source.lastIndexOf('\n', m.range.first) + 1
                if (source.substring(lineStart, m.range.first).trimStart().startsWith("#define")) continue
                val end = closingParen(source, m.range.last + 1)
                val line = source.substring(0, m.range.first).count { it == '\n' } + 1
                val args = source.substring(m.range.last + 1, end)
                val format = stringLiteral.findAll(args).joinToString("") { it.groupValues[1] }
                calls += LogCall("${file.name}:$line", format, args)
            }
        }
        return calls
    }

    /** Index of the `)` that closes a call whose arguments start at [from]. Skips string and char literals. */
    private fun closingParen(src: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i < src.length) {
            when (src[i]) {
                '"', '\'' -> {
                    val quote = src[i]
                    i++
                    while (src[i] != quote) {
                        if (src[i] == '\\') i++
                        i++
                    }
                }
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        error("unclosed call at offset $from")
    }

    @Test
    fun no_log_call_formats_event_text() {
        val leaks = logCalls().filter { call ->
            val code = stringLiteral.replace(call.args, "\"\"")
            textArgument.containsMatchIn(code) || truncatedString.containsMatchIn(call.format)
        }
        assertTrue(
            leaks.isEmpty(),
            "LOG calls that write message text: " + leaks.joinToString { "${it.where} (${it.format})" },
        )
    }

    @Test
    fun event_log_line_keeps_type_text_length_audio_and_timings() {
        val event = logCalls().singleOrNull { it.format.contains("event type=") }
        assertNotNull(event, "the pipeline event log line (\"event type=\") is missing")
        event!!
        for (field in listOf("type=%d", "text_len=%zu", "audio=%zu", "stt=%.0fms", "tts=%.0fms")) {
            assertTrue(event.format.contains(field), "${event.where} must log `$field`; format is: ${event.format}")
        }
        val code = stringLiteral.replace(event.args, "\"\"")
        assertTrue(code.contains("event.text.size()"), "${event.where} must pass event.text.size() for text_len")
    }
}
