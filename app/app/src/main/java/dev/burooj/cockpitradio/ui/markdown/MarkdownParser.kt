package dev.burooj.cockpitradio.ui.markdown

import androidx.compose.runtime.Immutable

/**
 * A small Markdown parser for bot replies (T-222), written for text that is still streaming in.
 *
 * Why our own and not a library: a reply is re-parsed on every delta, and what matters most is that
 * partial Markdown never flickers or reflows. The rules below are chosen for that, and they are
 * easier to hold in 300 lines we own than to bend a general renderer to (decision recorded in
 * docs/proof/T-222/README.md). It covers what bots write in chat: headings, paragraphs, bullet and
 * numbered lists, quotes, rules, fenced code, pipe tables, and inline bold, italic, strike, code and
 * links. Anything else shows as its plain text.
 *
 * Streaming rules, so a growing reply only ever grows:
 *  - A fence that hasn't closed yet is already a code block (it doesn't show as text first).
 *  - A run of lines starting with `|` is a table from its first line: the header row shows as a
 *    table before the separator row arrives, and separator rows are never shown.
 *  - An unclosed `**`, `__` or backtick styles the rest of its paragraph, so text that will be bold
 *    is bold while it streams instead of showing its markers and then jumping.
 *  - A list's next marker, alone on the last line, is already an empty item.
 *  - Blocks before the last one never change as text is appended, so only the last one recomposes
 *    (MarkdownParserTest checks this on every prefix of its fixture).
 *
 * Time is linear in the text, whatever the text (T-222 review): a reply is parsed again on every
 * delta, and a bot can be made to write anything. So every line is read by hand, never by a regular
 * expression (even an anchored `^\s*[-*+]\s+(.*)$` tried every split of a run of spaces before a
 * stray U+0085, and 100,000 spaces took half a minute), no search runs past the end of its line more
 * than once, and text is built in builders rather than by joining strings again and again.
 * MarkdownParserTest's hostile inputs hold it to that.
 */
object MarkdownParser {
    @Immutable
    sealed interface Block {
        data class Heading(val level: Int, val text: List<Span>) : Block
        data class Paragraph(val text: List<Span>) : Block
        data class Code(val language: String, val code: String, val closed: Boolean) : Block
        data class Table(val header: List<List<Span>>, val rows: List<List<List<Span>>>) : Block
        data class ListBlock(val ordered: Boolean, val start: Int, val items: List<List<Span>>) : Block
        data class Quote(val text: List<Span>) : Block
        data object Rule : Block
    }

    /** A piece of inline text and how it is styled. [link] is the target of a `[text](url)`. */
    @Immutable
    data class Span(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strike: Boolean = false,
        val code: Boolean = false,
        val link: String? = null,
    )

    /** The spaces a list marker or quote may have around it: what `\s` matched in the regular expressions these replaced. */
    private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\u000B' || c == '\u000C' || c == '\r'

    private fun skipSpaces(line: String, from: Int): Int {
        var k = from
        while (k < line.length && isSpace(line[k])) k++
        return k
    }

    /**
     * Where a list marker ends, or -1: after `-`, `*` or `+`, or after one to nine digits and `.` or
     * `)`. With [streaming] an ordered marker's `.` or `)` may be yet to come.
     */
    private fun markerEnd(line: String, ordered: Boolean, streaming: Boolean = false): Int {
        val k = skipSpaces(line, 0)
        if (!ordered) return if (k < line.length && line[k] in "-*+") k + 1 else -1
        var j = k
        while (j < line.length && j - k <= 9 && line[j] in '0'..'9') j++
        if (j == k || j - k > 9) return -1
        if (j < line.length && (line[j] == '.' || line[j] == ')')) return j + 1
        return if (streaming) j else -1
    }

    /** A list item's text: the marker, at least one space, then the rest of the line. Null if [line] isn't one. */
    private fun listItem(line: String, ordered: Boolean): String? {
        val m = markerEnd(line, ordered)
        if (m < 0 || m >= line.length || !isSpace(line[m])) return null
        return line.substring(skipSpaces(line, m)).removeSuffix("\r")
    }

    /** An ordered item's number. */
    private fun listStart(line: String): Int {
        val k = skipSpaces(line, 0)
        var j = k
        while (j < line.length && line[j] in '0'..'9') j++
        return line.substring(k, j).toInt()
    }

    /** A list marker alone at the end of the text, nothing after it yet. */
    private fun bareMarker(line: String, ordered: Boolean): Boolean {
        val m = markerEnd(line, ordered, streaming = true)
        return m >= 0 && skipSpaces(line, m) == line.length
    }

    /** A quote line's text: up to three spaces, `>`, an optional space, then the rest. Null if [line] isn't one. */
    private fun quote(line: String): String? {
        var k = 0
        while (k < line.length && k < 3 && isSpace(line[k])) k++
        if (k >= line.length || line[k] != '>') return null
        k++
        if (k < line.length && isSpace(line[k])) k++
        return line.substring(k).removeSuffix("\r")
    }

    private class Fence(val marker: String, val language: String)

    /** A fence line: up to three spaces, three or more backticks or tildes, then an optional language. */
    private fun fence(line: String): Fence? {
        var k = indent(line) ?: return null
        val c = line.getOrNull(k)
        if (c != '`' && c != '~') return null
        val start = k
        while (k < line.length && line[k] == c) k++
        if (k - start < 3) return null
        val marker = line.substring(start, k)
        while (k < line.length && line[k].isWhitespace()) k++
        val langStart = k
        while (k < line.length && (line[k].isLetterOrDigit() || line[k] in "_+#.-")) k++
        val language = line.substring(langStart, k)
        while (k < line.length && line[k].isWhitespace()) k++
        return if (k == line.length) Fence(marker, language) else null
    }

    /** The line that closes a fence opened with [marker]: the same character, at least as many, nothing else. */
    private fun closesFence(line: String, marker: String): Boolean {
        val t = line.trim()
        return t.length >= marker.length && t.all { it == marker[0] }
    }

    /** Where a line's text starts after up to three leading spaces, or null if it is indented further. */
    private fun indent(line: String): Int? {
        var k = 0
        while (k < line.length && k < 4 && line[k].isWhitespace()) k++
        return if (k <= 3) k else null
    }

    /** A heading line (`#` to `######`, then a space) as its level and text, or null. */
    private fun heading(line: String): Pair<Int, String>? {
        var k = indent(line) ?: return null
        val start = k
        while (k < line.length && line[k] == '#') k++
        val level = k - start
        if (level !in 1..6 || k >= line.length || !line[k].isWhitespace()) return null
        var text = line.substring(k).trim()
        // A closing run of #s, after a space (or alone), isn't part of the heading.
        var end = text.length
        while (end > 0 && text[end - 1] == '#') end--
        if (end < text.length && (end == 0 || text[end - 1].isWhitespace())) text = text.substring(0, end).trimEnd()
        return level to text
    }

    /** A thematic break: three or more of the same `-`, `*` or `_`, with only spaces between. */
    private fun rule(line: String): Boolean {
        val k = indent(line) ?: return false
        val c = line.getOrNull(k)?.takeIf { it == '-' || it == '*' || it == '_' } ?: return false
        var count = 0
        for (j in k until line.length) {
            when {
                line[j] == c -> count++
                !line[j].isWhitespace() -> return false
            }
        }
        return count >= 3
    }

    /** A table's separator row: cells of dashes with optional colons, between pipes. */
    private fun tableSeparator(line: String): Boolean {
        var row = line.trim()
        if (row.startsWith("|")) row = row.substring(1)
        if (row.endsWith("|")) row = row.dropLast(1)
        return row.split('|').all { cell ->
            val t = cell.trim().removePrefix(":").removeSuffix(":")
            t.isNotEmpty() && t.all { it == '-' }
        }
    }

    fun parse(markdown: String): List<Block> {
        val lines = markdown.replace("\r\n", "\n").split("\n")
        val blocks = mutableListOf<Block>()
        var i = 0
        val paragraph = StringBuilder()
        var inParagraph = false

        fun flushParagraph() {
            if (inParagraph) {
                blocks += Block.Paragraph(inline(paragraph.toString()))
                paragraph.setLength(0)
                inParagraph = false
            }
        }

        while (i < lines.size) {
            val line = lines[i]
            val fence = fence(line)
            if (fence != null) {
                flushParagraph()
                val body = StringBuilder()
                i++
                var closed = false
                var first = true
                while (i < lines.size) {
                    if (closesFence(lines[i], fence.marker)) {
                        closed = true
                        i++
                        break
                    }
                    if (!first) body.append('\n')
                    body.append(lines[i])
                    first = false
                    i++
                }
                blocks += Block.Code(fence.language, body.toString(), closed)
                continue
            }
            if (line.trimStart().startsWith("|")) {
                flushParagraph()
                val rows = mutableListOf<List<List<Span>>>()
                while (i < lines.size && lines[i].trimStart().startsWith("|")) {
                    if (!tableSeparator(lines[i])) rows += cells(lines[i]).map { inline(it) }
                    i++
                }
                if (rows.isNotEmpty()) blocks += Block.Table(rows.first(), rows.drop(1))
                continue
            }
            val heading = heading(line)
            when {
                line.isBlank() -> flushParagraph()
                heading != null -> {
                    flushParagraph()
                    blocks += Block.Heading(heading.first, inline(heading.second))
                }
                !inParagraph && rule(line) -> blocks += Block.Rule
                listItem(line, ordered = false) != null || listItem(line, ordered = true) != null -> {
                    flushParagraph()
                    val ordered = listItem(line, ordered = true) != null
                    val start = if (ordered) listStart(line) else 1
                    val items = mutableListOf<StringBuilder>()
                    while (i < lines.size) {
                        val l = lines[i]
                        val item = listItem(l, ordered)
                        when {
                            item != null -> items += StringBuilder(item)
                            // The next item's marker has arrived but nothing after it yet: it is
                            // already that item, so the list doesn't split and then rejoin.
                            i == lines.lastIndex && bareMarker(l, ordered) -> items += StringBuilder()
                            // A wrapped line carries on the item above it.
                            l.isNotBlank() && l.startsWith("  ") && items.isNotEmpty() -> items.last().append('\n').append(l.trim())
                            else -> break
                        }
                        i++
                    }
                    blocks += Block.ListBlock(ordered, start, items.map { inline(it.toString()) })
                    continue
                }
                quote(line) != null -> {
                    flushParagraph()
                    val quoted = StringBuilder()
                    var first = true
                    while (i < lines.size) {
                        val text = quote(lines[i]) ?: break
                        if (!first) quoted.append('\n')
                        quoted.append(text)
                        first = false
                        i++
                    }
                    blocks += Block.Quote(inline(quoted.toString()))
                    continue
                }
                else -> {
                    if (inParagraph) paragraph.append('\n')
                    paragraph.append(line)
                    inParagraph = true
                }
            }
            i++
        }
        flushParagraph()
        return blocks
    }

    /** A table row's cells: the outer pipes dropped, split on the pipes between (`\|` is a literal pipe). */
    private fun cells(line: String): List<String> {
        var row = line.trim().removePrefix("|")
        if (row.endsWith("|") && !row.endsWith("\\|")) row = row.dropLast(1)
        val out = mutableListOf<String>()
        val cell = StringBuilder()
        var k = 0
        while (k < row.length) {
            val c = row[k]
            if (c == '\\' && k + 1 < row.length && row[k + 1] == '|') {
                cell.append('|'); k += 2; continue
            }
            if (c == '|') {
                out += cell.toString().trim(); cell.clear()
            } else {
                cell.append(c)
            }
            k++
        }
        out += cell.toString().trim()
        return out
    }

    /** Inline Markdown as styled spans. */
    fun inline(text: String): List<Span> {
        val n = text.length
        // Where each position's line ends, and where the next `](` and `)` are: looked up, not searched
        // for again from every `[` and `*`, so a line of them stays linear.
        val lineEnd = IntArray(n + 1).also { a ->
            a[n] = n
            for (k in n - 1 downTo 0) a[k] = if (text[k] == '\n') k else a[k + 1]
        }
        val nextLinkMiddle by lazy(LazyThreadSafetyMode.NONE) {
            IntArray(n + 1).also { a ->
                a[n] = -1
                for (k in n - 1 downTo 0) a[k] = if (text[k] == ']' && text.getOrNull(k + 1) == '(') k else a[k + 1]
            }
        }
        val nextParen by lazy(LazyThreadSafetyMode.NONE) {
            IntArray(n + 1).also { a ->
                a[n] = -1
                for (k in n - 1 downTo 0) a[k] = if (text[k] == ')') k else a[k + 1]
            }
        }

        val spans = mutableListOf<Span>()
        // The span being built: its text grows in place while the style stays the same.
        val current = StringBuilder()
        var style = Span("")
        var bold = false
        var italic = false
        var strike = false
        val plain = StringBuilder()
        var i = 0

        fun emit(s: CharSequence, code: Boolean = false, link: String? = null) {
            if (s.isEmpty()) return
            val next = Span("", bold, italic, strike, code, link)
            if (current.isNotEmpty() && next != style) {
                spans += style.copy(text = current.toString())
                current.setLength(0)
            }
            style = next
            current.append(s)
        }

        fun flush() {
            emit(plain)
            plain.setLength(0)
        }

        while (i < n) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < n && text[i + 1] in "\\`*_~[]()#|>-+.!" -> {
                    plain.append(text[i + 1]); i += 2
                }
                c == '`' -> {
                    var ticks = 0
                    while (i + ticks < n && text[i + ticks] == '`') ticks++
                    // The closing run is exactly as long as the opening one.
                    var close = -1
                    var j = i + ticks
                    while (j < n) {
                        if (text[j] != '`') { j++; continue }
                        var run = 0
                        while (j + run < n && text[j + run] == '`') run++
                        if (run == ticks) { close = j; break }
                        j += run
                    }
                    flush()
                    // Unclosed while streaming: the rest is code, so it doesn't jump from text to code.
                    val end = if (close < 0) n else close
                    emit(text.substring(i + ticks, end).let { if (ticks > 1) it.trim() else it }, code = true)
                    i = if (close < 0) n else close + ticks
                }
                (c == '*' || c == '_') && i + 1 < n && text[i + 1] == c -> {
                    flush()
                    bold = !bold
                    i += 2
                }
                c == '~' && i + 1 < n && text[i + 1] == '~' -> {
                    flush()
                    strike = !strike
                    i += 2
                }
                (c == '*' || c == '_') && italicMarker(text, i, italic, lineEnd) -> {
                    flush()
                    italic = !italic
                    i += 1
                }
                c == '[' -> {
                    val closeText = nextLinkMiddle[i]
                    val closeUrl = if (closeText >= 0) nextParen[closeText + 2] else -1
                    if (closeText >= 0 && closeUrl >= 0 && closeUrl < lineEnd[i]) {
                        flush()
                        emit(text.substring(i + 1, closeText), link = text.substring(closeText + 2, closeUrl))
                        i = closeUrl + 1
                    } else {
                        plain.append(c); i++
                    }
                }
                else -> {
                    plain.append(c); i++
                }
            }
        }
        flush()
        if (current.isNotEmpty()) spans += style.copy(text = current.toString())
        return spans
    }

    /**
     * A single `*` or `_` is emphasis only where it opens before a word or closes after one, and an
     * underscore only at a word's edge (so `snake_case` and `2 * 3` stay as written).
     */
    private fun italicMarker(text: String, i: Int, open: Boolean, lineEnd: IntArray): Boolean {
        val before = text.getOrNull(i - 1)
        val after = text.getOrNull(i + 1)
        if (open) {
            return before != null && !before.isWhitespace() && (after == null || !after.isLetterOrDigit())
        }
        val opens = after != null && !after.isWhitespace() && (before == null || !before.isLetterOrDigit())
        // Only an opener with a partner later on the same line: a lone `*` stays a star. The search
        // stops at the line's end, and from each marker reaches only the next one, so it is linear.
        if (!opens) return false
        val end = lineEnd[i]
        for (k in i + 1 until end) if (text[k] == text[i]) return true
        return false
    }
}
