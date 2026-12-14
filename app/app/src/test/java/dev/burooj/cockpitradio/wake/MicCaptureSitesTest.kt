package dev.burooj.cockpitradio.wake

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * T-220: "with no headset and the default setting the microphone is not captured at all" holds by
 * construction only while nothing else in Radio opens it. The call's own front and wake listening's
 * [MicCapture] are the two places that create an `AudioRecord`; a third would have to be argued for here.
 */
class MicCaptureSitesTest {
    @Test
    fun `only the call's front and wake listening's capture create an AudioRecord`() {
        val sources = File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }
        val makers = sources.filter { Regex("""AudioRecord(\.Builder)?\(""").containsMatchIn(it.readText()) }.map { it.name }.sorted().toList()
        assertEquals(listOf("MicCapture.kt", "VoiceFront.kt"), makers)
    }

    @Test
    fun `only the wake service's listener opens a wake capture`() {
        val openers = File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""MicCapture\.open\(""").containsMatchIn(it.readText()) }.map { it.name }.sorted().toList()
        assertEquals(listOf("WakeService.kt"), openers)
    }
}
