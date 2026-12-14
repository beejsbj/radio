package dev.burooj.cockpitradio.ui.markdown

import dev.burooj.cockpitradio.ui.ConversationFixture
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Block
import dev.burooj.cockpitradio.ui.markdown.MarkdownParser.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reply parser (T-222): Markdown bots write in chat, including while it is still streaming in. */
class MarkdownParserTest {
    private fun plain(blocks: List<Span>) = blocks.joinToString("") { it.text }

    @Test fun `a reply with a heading, a code block and a table becomes those blocks`() {
        val blocks = MarkdownParser.parse(ConversationFixture.reply)
        assertEquals(
            listOf(Block.Heading::class, Block.Paragraph::class, Block.Code::class, Block.Table::class),
            blocks.map { it::class },
        )
        val heading = blocks[0] as Block.Heading
        assertEquals(2, heading.level)
        assertEquals("Deploy checklist", plain(heading.text))
        val paragraph = (blocks[1] as Block.Paragraph).text
        assertEquals(Span("staging", bold = true), paragraph.single { it.bold })
        val code = blocks[2] as Block.Code
        assertEquals("kotlin", code.language)
        assertEquals(true, code.closed)
        assertEquals("fun ship(env: String) {\n    // only after the smoke test\n    deploy(env, dryRun = false)\n}", code.code)
        val table = blocks[3] as Block.Table
        assertEquals(listOf("Region", "Status", "Latency"), table.header.map(::plain))
        // The separator row is layout, not a row.
        assertEquals(listOf(listOf("eu-west", "healthy", "41 ms"), listOf("us-east", "degraded", "212 ms")),
            table.rows.map { row -> row.map(::plain) })
    }

    @Test fun `a code fence that hasn't closed yet is already code`() {
        assertEquals(listOf(Block.Code("py", "print(1)", closed = false)), MarkdownParser.parse("```py\nprint(1)"))
    }

    @Test fun `a table's header row is a table before its separator arrives`() {
        val table = MarkdownParser.parse("| a | b |").single() as Block.Table
        assertEquals(listOf("a", "b"), table.header.map(::plain))
        assertEquals(emptyList<Any>(), table.rows)
    }

    @Test fun `unclosed bold and code style the rest of the text while it streams`() {
        assertEquals(listOf(Span("say "), Span("hel", bold = true)), MarkdownParser.inline("say **hel"))
        assertEquals(listOf(Span("run "), Span("ls -", code = true)), MarkdownParser.inline("run `ls -"))
    }

    @Test fun `stars and underscores inside words and sums stay as written`() {
        assertEquals(listOf(Span("snake_case and 2 * 3")), MarkdownParser.inline("snake_case and 2 * 3"))
        assertEquals(listOf(Span("a "), Span("b", italic = true), Span(" c")), MarkdownParser.inline("a *b* c"))
    }

    @Test fun `lists, quotes and links`() {
        val blocks = MarkdownParser.parse("1. one\n2. two\n\n> said\n\nsee [docs](https://example.com)")
        assertEquals(Block.ListBlock(true, 1, listOf(listOf(Span("one")), listOf(Span("two")))), blocks[0])
        assertEquals(Block.Quote(listOf(Span("said"))), blocks[1])
        assertEquals(Span("docs", link = "https://example.com"), (blocks[2] as Block.Paragraph).text.last())
    }

    @Test fun `as a reply streams in, the blocks above the last one never change`() {
        val text = ConversationFixture.reply + "\n\n- first\n- second\n\n> done"
        val whole = MarkdownParser.parse(text)
        for (end in 1..text.length) {
            val partial = MarkdownParser.parse(text.substring(0, end))
            assertEquals("after ${end} characters", whole.take(partial.size - 1), partial.dropLast(1))
        }
    }

    // Hostile input (T-222 review). A reply is parsed again on every delta, so a parse must take time in
    // proportion to the text. Each input below took well over the bound before the parser was made
    // linear (a heading padded with 2,000 spaces took 5.7 s); a linear parse of each takes a small part
    // of it. The quadratic cases are sized so that even a fast JVM can't hide the square (on the Mac,
    // a fifth of these sizes still ran in under half a second).

    @Test(timeout = BOUND_MS) fun `a heading padded with spaces`() {
        val heading = MarkdownParser.parse("# a" + " ".repeat(3_000) + "b").single() as Block.Heading
        assertEquals("a" + " ".repeat(3_000) + "b", plain(heading.text))
    }

    @Test(timeout = BOUND_MS) fun `a fence line padded with spaces that isn't a fence`() {
        val blocks = MarkdownParser.parse("```" + " ".repeat(50_000) + "a b")
        assertEquals(listOf(Block.Paragraph::class), blocks.map { it::class })
    }

    @Test(timeout = BOUND_MS) fun `a table row padded with spaces that isn't a separator`() {
        val table = MarkdownParser.parse("| -" + " ".repeat(50_000) + "x").single() as Block.Table
        assertEquals("-" + " ".repeat(50_000) + "x", plain(table.header.single()))
    }

    @Test(timeout = BOUND_MS) fun `brackets that never become a link`() {
        val brackets = "[".repeat(200_000)
        assertEquals(brackets, plain((MarkdownParser.parse(brackets).single() as Block.Paragraph).text))
        val unclosed = "[a](b".repeat(40_000)
        assertEquals(unclosed, plain((MarkdownParser.parse(unclosed).single() as Block.Paragraph).text))
    }

    @Test(timeout = BOUND_MS) fun `many code spans`() {
        val spans = MarkdownParser.inline("`a` ".repeat(250_000))
        assertEquals(500_000, spans.size)
        assertEquals(Span("a", code = true), spans.first())
    }

    @Test(timeout = BOUND_MS) fun `emphasis markers that open and close around nothing`() {
        val spans = MarkdownParser.inline("x****".repeat(500_000))
        assertEquals(listOf(Span("x".repeat(500_000))), spans)
    }

    @Test(timeout = BOUND_MS) fun `a list item that carries on for many lines`() {
        val list = MarkdownParser.parse("- a\n" + "  b\n".repeat(400_000)).single() as Block.ListBlock
        assertEquals("a" + "\nb".repeat(400_000), plain(list.items.single()))
    }

    @Test(timeout = BOUND_MS) fun `list markers padded with spaces before a stray line separator`() {
        // A regex's `.` stops at U+0085 and U+2028, so `\\s+(.*)` tried every split of the spaces.
        for (marker in listOf("- ", "1. ")) {
            for (separator in listOf("\u0085", "\u2028")) {
                val list = MarkdownParser.parse(marker + " ".repeat(100_000) + separator + "x").single() as Block.ListBlock
                assertEquals(separator + "x", plain(list.items.single()))
            }
        }
    }

    // quote() has its own hostile inputs (T-246): 100,000 characters, each in under 50 ms once the JVM is warm.
    // It is the best of five runs after three warm-ups, so one slow turn on a busy machine (other builds run
    // here) doesn't fail it, while a parse that is truly slower, or quadratic, still does: the quadratic
    // mutant this was checked against (docs/proof/T-246) takes seconds.
    @Test fun `quote lines of 100k hostile characters parse in under 50 ms`() {
        val inputs = mapOf(
            "one long quote line" to ">" + "a".repeat(100_000),
            "a run of markers" to ">".repeat(100_000),
            "marker, spaces, then a stray line separator" to "> " + " ".repeat(100_000) + "\u0085x",
            "spaces before a marker that is too deep" to " ".repeat(100_000) + ">x",
            "many short quote lines" to "> a\n".repeat(25_000),
            "many quote lines split by bare carriage returns" to "> a\r".repeat(25_000),
            "many quote lines split by U+2028" to ">a\u2028".repeat(33_334),
        )
        for ((name, text) in inputs) {
            repeat(3) { MarkdownParser.parse(text) }
            val best = (1..5).minOf { measureMs { MarkdownParser.parse(text) } }
            assertTrue("$name took $best ms for ${text.length} characters", best < QUOTE_BOUND_MS)
        }
        // And the answers are the right ones, so a fast wrong parse can't pass.
        assertEquals("a".repeat(100_000), plain((MarkdownParser.parse(">" + "a".repeat(100_000)).single() as Block.Quote).text))
        assertEquals(Block.Quote::class, MarkdownParser.parse("> a\r".repeat(3)).first()::class)
        assertEquals(Block.Paragraph::class, MarkdownParser.parse(" ".repeat(10) + ">x").single()::class)
    }

    private fun measureMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    private companion object {
        const val BOUND_MS = 2_000L
        const val QUOTE_BOUND_MS = 50L
    }
}
