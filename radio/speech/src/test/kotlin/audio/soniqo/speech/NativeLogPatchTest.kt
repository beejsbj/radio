package audio.soniqo.speech

import dev.burooj.cockpitradio.buildlogic.NativeLogPatch
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/**
 * T-284: the build patches soniqo's prebuilt `libspeech_android.so` so its event log line no longer
 * prints the first 60 characters of a transcript or reply (`text='%.60s'` becomes `text='%.0s' `).
 * These tests hold the patch function on synthetic bytes: it must change exactly the one occurrence,
 * keep the length, and refuse anything else, so an AAR upgrade that moves the string stops the build.
 */
class NativeLogPatchTest {
    private val original = "text='%.60s'"
    private val patched = "text='%.0s' "

    /** A stand-in for the library: some bytes (including a NUL and high bytes), the format string, more bytes. */
    private fun library(vararg strings: String): ByteArray =
        strings.joinToString("") { "\u0000ELFÿ\u0001event type=%d $it audio=%zu\u0000" }
            .toByteArray(Charsets.ISO_8859_1)

    @Test fun the_original_and_patched_strings_have_the_same_length() {
        assertEquals(original.length, patched.length)
        assertArrayEquals(original.toByteArray(Charsets.US_ASCII), NativeLogPatch.ORIGINAL)
        assertArrayEquals(patched.toByteArray(Charsets.US_ASCII), NativeLogPatch.PATCHED)
    }

    @Test fun one_occurrence_is_rewritten_in_place_with_the_length_kept() {
        val before = library(original)
        val after = NativeLogPatch.patch(before, "synthetic.so")
        assertEquals(before.size, after.size)
        assertEquals(0, NativeLogPatch.count(after, NativeLogPatch.ORIGINAL))
        assertEquals(1, NativeLogPatch.count(after, NativeLogPatch.PATCHED))
        assertArrayEquals(library(patched), after)
    }

    @Test fun every_other_byte_is_untouched() {
        val before = library(original)
        val after = NativeLogPatch.patch(before, "synthetic.so")
        val changed = before.indices.filter { before[it] != after[it] }
        // "60s'" becomes "0s' ": only bytes inside the string may differ.
        val start = String(before, Charsets.ISO_8859_1).indexOf(original)
        assertTrue(changed.isNotEmpty())
        assertTrue(changed.all { it in start until start + original.length })
    }

    @Test fun the_input_array_is_not_modified() {
        val before = library(original)
        val copy = before.copyOf()
        NativeLogPatch.patch(before, "synthetic.so")
        assertArrayEquals(copy, before)
    }

    @Test fun zero_occurrences_fail_the_build_and_name_the_file() {
        val e = failure { NativeLogPatch.patch(library("text='%s'"), "lib/arm64-v8a/libspeech_android.so") }
        assertTrue("lib/arm64-v8a/libspeech_android.so" in e.message!!, e.message!!)
        assertTrue("found 0" in e.message!!, e.message!!)
    }

    @Test fun two_occurrences_fail_the_build() {
        val e = failure { NativeLogPatch.patch(library(original, original), "synthetic.so") }
        assertTrue("found 2" in e.message!!, e.message!!)
    }

    @Test fun an_already_patched_library_fails_patch_because_the_original_is_gone() {
        failure { NativeLogPatch.patch(library(patched), "synthetic.so") }
    }

    @Test fun requirePatched_accepts_a_patched_library_only() {
        NativeLogPatch.requirePatched(library(patched), "synthetic.so")
        // Original still there (an unpatched library), no patched string, or both.
        failure { NativeLogPatch.requirePatched(library(original), "synthetic.so") }
        failure { NativeLogPatch.requirePatched(library("text='%s'"), "synthetic.so") }
        failure { NativeLogPatch.requirePatched(library(patched, original), "synthetic.so") }
        failure { NativeLogPatch.requirePatched(library(patched, patched), "synthetic.so") }
    }

    private fun failure(block: () -> Unit): IllegalStateException {
        try {
            block()
        } catch (e: IllegalStateException) {
            return e
        }
        fail<Unit>("expected the build to fail (IllegalStateException)")
        throw AssertionError()
    }
}
