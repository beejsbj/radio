// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   web/src/lib/streamingMarkdown.ts (stabilizeIncompleteMarkdown, stabilizeInlineSegment, stabilizeIncompleteLinkOrImage)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.markdown

/**
 * Holds half-written Markdown steady while a reply streams (T-269 wave 2), so the screen never shows a
 * marker that is about to turn into styling. Radio's parser already keeps an open fence a code block, a
 * table a table and an open `**` or backtick styled; this closes what it can't, in the paragraph still
 * being written:
 *  - a single `*` or `_` and `~~`, so italic and struck text are styled from their first letter;
 *  - a link whose address hasn't finished, `[the docs](https://exa`, which shows as its words alone;
 *  - a marker with nothing after it yet ("Hello **"), which is left out until its text arrives.
 *
 * Complete Markdown comes back unchanged, and so does text inside an open fence. Linear in the text, as
 * the parser is (T-222 review): every character is looked at a bounded number of times.
 */
object StreamingMarkdown {
    /** What [text], still streaming, should be parsed as. */
    fun steady(text: String): String {
        if (text.isBlank()) return text
        val tailStart = tailStart(text) ?: return text
        val tail = text.substring(tailStart)
        if (tail.isEmpty()) return text
        val steadied = inline(tail)
        return if (steadied == tail) text else text.substring(0, tailStart) + steadied
    }

    /** A link whose address hasn't arrived yet points here; the renderer shows it as its words. */
    internal const val INCOMPLETE_LINK = "radio-incomplete-link"

    /** Where the paragraph being written starts: after the last blank line, or null inside an open fence. */
    private fun tailStart(text: String): Int? {
        var fence: String? = null
        var tail = 0
        var lineStart = 0
        while (lineStart <= text.length) {
            val nl = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val line = text.substring(lineStart, nl)
            val next = nl + 1
            val trimmed = line.trim()
            val marker = fenceMarker(trimmed)
            if (fence != null) {
                if (marker != null && marker[0] == fence[0] && marker.length >= fence.length && trimmed.length == marker.length) {
                    fence = null
                    tail = minOf(next, text.length)
                }
            } else if (trimmed.isEmpty()) {
                tail = minOf(next, text.length)
            } else if (marker != null && !(marker[0] == '`' && trimmed.substring(marker.length).contains('`'))) {
                fence = marker
            }
            lineStart = next
        }
        return if (fence != null) null else tail
    }

    private fun fenceMarker(trimmed: String): String? {
        val c = trimmed.firstOrNull() ?: return null
        if (c != '`' && c != '~') return null
        var k = 0
        while (k < trimmed.length && trimmed[k] == c) k++
        return if (k >= 3) trimmed.substring(0, k) else null
    }

    private const val MAX_OPEN = 32

    private class Open(val token: String, val pos: Int)

    private fun isWord(c: Char?) = c != null && c.isLetterOrDigit()
    private fun isSpace(c: Char?) = c != null && c.isWhitespace()

    /** Closes the open inline markers of [segment], the paragraph being written. */
    private fun inline(segment: String): String {
        val input = steadyLink(segment)
        val stack = ArrayList<Open>()
        var openCode = -1
        var codeLen = 0
        var i = 0
        var atLineStart = true
        // A `](` with no `)` before this point on its line: later ones on that line needn't look again.
        var noCloseUntil = -1
        val n = input.length
        fun last(token: String): Int {
            for (k in stack.indices.reversed()) if (stack[k].token == token) return k
            return -1
        }
        while (i < n) {
            // Past this many open markers the text isn't prose: leave it as the parser reads it, and stay linear.
            if (stack.size > MAX_OPEN) return segment
            if (atLineStart && openCode < 0) {
                // A list marker at a line's start is not emphasis.
                var k = i
                while (k < n && (input[k] == ' ' || input[k] == '\t')) k++
                if (k < n && input[k] in "-*+" && (k + 1 == n || input[k + 1] == ' ' || input[k + 1] == '\t')) {
                    i = k + 1
                    atLineStart = false
                    continue
                }
            }
            val c = input[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (c != ' ' && c != '\t' && c != '\r') atLineStart = false
            if (c == '\\' && openCode < 0) { i += 2; continue }
            if (c == '`') {
                var run = 1
                while (i + run < n && input[i + run] == '`') run++
                if (openCode < 0) { openCode = i; codeLen = run } else if (codeLen == run) openCode = -1
                i += run
                continue
            }
            if (openCode >= 0) { i++; continue }
            // A link's address: its underscores and stars are not emphasis. It ends at the line's first `)`, as the parser reads it.
            if (c == ']' && i + 1 < n && input[i + 1] == '(' && i >= noCloseUntil) {
                var j = i + 2
                while (j < n && input[j] != ')' && input[j] != '\n') j++
                if (j < n && input[j] == ')') { i = j + 1; continue }
                noCloseUntil = j
            }
            val prev = input.getOrNull(i - 1)
            if (c == '~' && input.getOrNull(i + 1) == '~' && input.getOrNull(i + 2) != '~') {
                val next = input.getOrNull(i + 2)
                val canClose = prev != null && !isSpace(prev)
                val canOpen = next == null || !isSpace(next)
                val match = if (canClose) last("~~") else -1
                if (match >= 0) stack.removeAt(match) else if (canOpen) stack += Open("~~", i)
                i += 2
                continue
            }
            if (c == '*' || c == '_') {
                var run = 1
                while (i + run < n && input[i + run] == c) run++
                val next = input.getOrNull(i + run)
                val token = c.toString().repeat(minOf(run, 2))
                val canClose: Boolean
                val canOpen: Boolean
                if (c == '*') {
                    canClose = prev != null && !isSpace(prev)
                    canOpen = next == null || !isSpace(next)
                } else {
                    canClose = prev != null && !isSpace(prev) && !isWord(next)
                    canOpen = !isWord(prev) && (next == null || !isSpace(next))
                }
                if (run <= 2) {
                    val match = if (canClose) last(token) else -1
                    if (match >= 0) stack.removeAt(match) else if (canOpen) stack += Open(token, i)
                }
                // A run of three or more is left as it is: the parser reads it as written.
                i += run
                continue
            }
            i++
        }
        if (openCode >= 0) {
            val body = input.substring(openCode + codeLen)
            // A bare backtick with no code after it yet is left out; otherwise the parser already keeps the rest code.
            return if (body.isBlank()) input.substring(0, openCode) else input
        }
        if (stack.isEmpty()) return input
        var result = input
        // A marker with nothing after it yet ("Hello **") is left out until its text arrives.
        while (stack.isNotEmpty() && result.substring(stack.last().pos + stack.last().token.length).isBlank()) {
            result = result.substring(0, stack.last().pos)
            stack.removeAt(stack.lastIndex)
        }
        if (stack.isEmpty()) return result
        // Close before trailing spaces, so "**very " reads as bold "very" and a space.
        val core = result.trimEnd(' ', '\t')
        val closing = buildString { for (k in stack.indices.reversed()) append(stack[k].token) }
        return core + closing + result.substring(core.length)
    }

    /** An unfinished link at the end, `[words](https://exa`, becomes `[words](radio-incomplete-link)`. */
    private fun steadyLink(segment: String): String {
        var inCode = 0
        var lastOpen = -1
        var pending = -1 // where the pending link's `[` is
        var parenStart = -1
        var i = 0
        val n = segment.length
        while (i < n) {
            val c = segment[i]
            if (c == '\\' && inCode == 0) { i += 2; continue }
            if (c == '`') {
                var run = 1
                while (i + run < n && segment[i + run] == '`') run++
                if (inCode == 0) inCode = run else if (inCode == run) inCode = 0
                i += run
                continue
            }
            if (inCode > 0) { i++; continue }
            if (pending >= 0) {
                if (c == ')') { pending = -1; lastOpen = -1 } else if (c == '\n') pending = -1
                i++
                continue
            }
            when {
                c == '[' -> lastOpen = i
                c == ']' && lastOpen >= 0 -> if (i + 1 < n && segment[i + 1] == '(') {
                    pending = lastOpen
                    parenStart = i + 1
                    i++
                } else lastOpen = -1
            }
            i++
        }
        if (inCode != 0 || pending < 0) return segment
        return segment.substring(0, parenStart) + "($INCOMPLETE_LINK)"
    }
}
