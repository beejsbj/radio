package dev.burooj.cockpitradio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * T-269's attribution proof (ADR 0005): every source file that took code or values from another project
 * says so in a header, every such file is listed in THIRD_PARTY_NOTICES at the repository root, and the
 * notices carry each licence's full text. It also keeps the "T3" name out of the app's own words.
 */
class NoticesTest {
    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "GLOSSARY.md").isFile && File(it, "app").isDirectory }
        ?: error("can't find the repository root above ${File("").absolutePath}")

    private val notices = File(root, "THIRD_PARTY_NOTICES")

    private fun noticesText(): String {
        assertTrue("THIRD_PARTY_NOTICES is missing at ${notices.path}", notices.isFile)
        return notices.readText()
    }

    /** Every Kotlin source under each module's `src/main`, as a path from the repository root. */
    private fun mainSources(): List<File> = File(root, "app").listFiles().orEmpty()
        .map { File(it, "src/main") }
        .filter { it.isDirectory }
        .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    private fun File.fromRoot(): String = relativeTo(root).invariantSeparatorsPath

    /** A header is a leading `//` comment that says "Adapted from" or "Values from" another project. */
    private fun hasHeader(file: File): Boolean = file.useLines { lines ->
        lines.takeWhile { it.startsWith("//") }.any { HEADER.containsMatchIn(it) }
    }

    @Test fun `every file with a header is listed in the notices, and every listed file has a header`() {
        val text = noticesText()
        val headed = mainSources().filter(::hasHeader).map { it.fromRoot() }.toSortedSet()
        val listed = LISTED.findAll(text).map { it.groupValues[1] }.toSortedSet()
        assertTrue("no file carries a header yet", headed.isNotEmpty())
        listed.forEach { assertTrue("$it is listed in THIRD_PARTY_NOTICES but doesn't exist", File(root, it).isFile) }
        assertEquals("files with a header vs files listed in THIRD_PARTY_NOTICES", headed, listed)
    }

    @Test fun `each header points at the notices file`() {
        mainSources().filter(::hasHeader).forEach { file ->
            val header = file.useLines { lines -> lines.takeWhile { it.startsWith("//") }.joinToString("\n") }
            assertTrue("${file.fromRoot()}'s header doesn't point at THIRD_PARTY_NOTICES", "See THIRD_PARTY_NOTICES" in header)
        }
    }

    @Test fun `the notices carry the MIT text with T3 Code's copyright, and the font's licence`() {
        val text = noticesText()
        assertTrue("T3 Code's copyright line", "Copyright (c) 2026 T3 Tools Inc." in text)
        assertTrue("the MIT permission paragraph", MIT_PERMISSION in text.replace(Regex("\\s+"), " "))
        assertTrue("the MIT warranty paragraph", MIT_WARRANTY in text.replace(Regex("\\s+"), " "))
        assertTrue("the not-affiliated statement", "not affiliated with" in text && "T3 Tools Inc." in text)
        assertTrue("DM Sans's licence", "SIL OPEN FONT LICENSE Version 1.1" in text && "DM Sans" in text)
    }

    @Test fun `a file that names Threebot is matched by Threebot's own MIT text in the notices`() {
        val text = noticesText()
        val namesThreebot = mainSources().any { file ->
            file.useLines { lines -> lines.takeWhile { it.startsWith("//") }.any { HEADER.containsMatchIn(it) && "Threebot" in it } }
        }
        if (namesThreebot) {
            assertTrue("Threebot's copyright line", "Copyright (c) 2026 Threebot contributors" in text)
            assertEquals("one MIT permission paragraph per MIT source", 2, Regex(Regex.escape(MIT_PERMISSION)).findAll(text.replace(Regex("\\s+"), " ")).count())
        }
    }

    @Test fun `the app never shows the name T3`() {
        // A string the app could draw: any literal outside a comment. Headers and comments may name the source.
        val offenders = mainSources().flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> !line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
                .filter { (_, line) -> SHOWN_T3.containsMatchIn(line) }
                .map { (i, line) -> "${file.fromRoot()}:${i + 1}: ${line.trim()}" }
        } + File(root, "app").walkTopDown()
            .filter { it.isFile && it.extension == "xml" && "/src/main/res/values" in it.invariantSeparatorsPath }
            .filter { SHOWN_T3_XML.containsMatchIn(it.readText()) }
            .map { it.fromRoot() }
        assertEquals("app text naming T3", emptyList<String>(), offenders)
    }

    private companion object {
        val HEADER = Regex("""^//\s*(Adapted from|Values from) """)
        /** A path in the notices' file lists, such as `app/app/src/main/java/…/Markdown.kt`. */
        val LISTED = Regex("""(?m)^\s*-\s+`?(app/[^\s`]+\.kt)`?""")
        val SHOWN_T3 = Regex(""""[^"]*\bT3\b[^"]*"""")
        val SHOWN_T3_XML = Regex(""">[^<]*\bT3\b[^<]*<""")
        const val MIT_PERMISSION = "Permission is hereby granted, free of charge, to any person obtaining a copy of this " +
            "software and associated documentation files (the \"Software\"), to deal in the Software without restriction"
        const val MIT_WARRANTY = "THE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND"
    }
}
