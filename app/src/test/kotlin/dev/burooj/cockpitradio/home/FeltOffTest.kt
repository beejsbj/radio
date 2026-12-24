package dev.burooj.cockpitradio.home

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class FeltOffTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `only counts when that is all he said`() {
        assertEquals(FeltOff.Kind.FELT_OFF, FeltOff.said("That felt off."))
        assertEquals(FeltOff.Kind.CUT_OFF, FeltOff.said("you're cutting me off"))
        assertNull(FeltOff.said("tell Sam that felt off to me"))
        assertNull(FeltOff.said("let me finish the list first"))
        assertNull(FeltOff.said(""))
    }

    @Test
    fun `marks survive a restart, and a half-written line only loses itself`() {
        val file = File(dir, "marks/felt-off.jsonl")
        val mark = FeltOffMark(5, FeltOff.Kind.CUT_OFF, build = "1.0", modeId = "command", phase = "SPEAKING", turnWaitMs = 700)
        FeltOffMarks(file).add(mark).getOrThrow()
        file.appendText("{\"atMs\":6,\n")
        FeltOffMarks(file).add(mark.copy(atMs = 7)).getOrThrow()
        file.appendText("{\"atMs\":8,")
        FeltOffMarks(file).add(mark.copy(atMs = 9)).getOrThrow()
        assertEquals(listOf(5L, 7L, 9L), FeltOffMarks(file).all().map { it.atMs })
        assertEquals(mark, FeltOffMarks(file).all().first())
    }
}
