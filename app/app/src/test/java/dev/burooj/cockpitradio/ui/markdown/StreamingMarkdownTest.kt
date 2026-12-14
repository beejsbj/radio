package dev.burooj.cockpitradio.ui.markdown

import dev.burooj.cockpitradio.ui.markdown.StreamingMarkdown.INCOMPLETE_LINK
import dev.burooj.cockpitradio.ui.markdown.StreamingMarkdown.steady
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-269 wave 2 (from Threebot): half-written Markdown is held steady while it streams. */
class StreamingMarkdownTest {
    @Test fun `complete Markdown comes back unchanged`() {
        listOf("plain words", "one\ntwo\nthree", "**bold** and *it* and `code`", "a [link](https://x.org) here", "- item\n- item", "2 * 3 = 6", "snake_case_name")
            .forEach { assertEquals(it, steady(it)) }
    }

    @Test fun `open italic and strike are closed, so they're styled from their first letter`() {
        assertEquals("an *itali*", steady("an *itali"))
        assertEquals("an _itali_", steady("an _itali"))
        assertEquals("gone ~~stru~~", steady("gone ~~stru"))
        assertEquals("**very** ", steady("**very "))
    }

    @Test fun `a marker with nothing after it yet is left out`() {
        assertEquals("Hello ", steady("Hello **"))
        assertEquals("Hello ", steady("Hello `"))
    }

    @Test fun `a link whose address hasn't finished shows as its words`() {
        assertEquals("see [the docs]($INCOMPLETE_LINK)", steady("see [the docs](https://exa"))
        assertEquals("see [the docs](https://x.org)", steady("see [the docs](https://x.org)"))
    }

    @Test fun `inside an open fence nothing changes, and earlier paragraphs are left alone`() {
        assertEquals("```kotlin\nval a = *b", steady("```kotlin\nval a = *b"))
        assertEquals("a *b\n\nc *d*", steady("a *b\n\nc *d"))
    }

    @Test fun `the parser shows no stray marker for a steadied partial`() {
        val spans = MarkdownParser.inline(steady("an *itali"))
        assertEquals("an itali", spans.joinToString("") { it.text })
        assertTrue(spans.last().italic)
    }

    @Test fun `hostile input stays linear`() {
        listOf("](".repeat(50_000), "_a ".repeat(30_000) + "b*c*".repeat(10_000), "*".repeat(100_000), "[".repeat(100_000))
            .forEach { input ->
                val start = System.nanoTime()
                steady(input)
                val ms = (System.nanoTime() - start) / 1_000_000
                assertTrue("took $ms ms on ${input.take(10)}…", ms < 500)
            }
    }
}
