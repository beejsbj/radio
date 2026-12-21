package dev.burooj.cockpitradio.backend

/**
 * Server-sent events, line by line (WHATWG "event stream" format, the subset contract v0 uses):
 * `id:`, `event:` and `data:` fields, comments starting with `:`, a blank line ending each event.
 */
class SseParser {
    data class Frame(val id: String?, val event: String?, val data: String)

    private var id: String? = null
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false

    /** Feed one line (without its line ending); returns a frame when the line completes one. */
    fun feed(line: String): Frame? {
        if (line.isEmpty()) {
            // Missing payload on a named result event is damaged evidence. Send the
            // empty payload through the same decoder as broken JSON. Ignore heartbeats.
            val frame = if (hasData || isEvidence(event)) Frame(id, event, data.toString()) else null
            id = null // Contract v0 requires each envelope to supply its own position.
            event = null
            data.clear()
            hasData = false
            return frame
        }
        if (line.startsWith(":")) return null
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "id" -> id = value
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
        return null
    }

    companion object {
        internal fun isEvidence(name: String?) = when (name) {
            "turn.started", "turn.completed", "message.completed", "message.deleted" -> true
            else -> false
        }

        /** Every complete frame in [text]. */
        fun parseAll(text: String): List<Frame> {
            val parser = SseParser()
            return text.split("\n").mapNotNull { parser.feed(it.removeSuffix("\r")) }
        }
    }
}
