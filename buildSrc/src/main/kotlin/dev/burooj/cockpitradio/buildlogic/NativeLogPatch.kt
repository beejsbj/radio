package dev.burooj.cockpitradio.buildlogic

/**
 * T-284. soniqo's prebuilt `libspeech_android.so` (audio.soniqo:speech:0.0.29) still carries the format
 * string `text='%.60s'`, so the first 60 characters of every transcript and reply reach logcat. The
 * source was fixed (T-282), but the app does not compile the source: it packages soniqo's binary.
 *
 * shortcut: rewrite those bytes in the binary at build time, to `text='%.0s' ` (the same length, so the
 * ELF layout is unchanged; `%.0s` consumes the argument and prints nothing). Upgrade path: build the
 * native code from source (radio/speech/UPSTREAM.md, "How it builds"), where jni_bridge.cpp already logs
 * `text_len`, and delete this file, the patch step in radio/speech/build.gradle.kts and the APK check in
 * app/build.gradle.kts.
 *
 * The build must stop unless the original string occurs exactly once in each library, so an AAR upgrade
 * that moves or doubles it makes someone look again. Plain Kotlin on purpose: see buildSrc/build.gradle.kts.
 */
object NativeLogPatch {
    val ORIGINAL: ByteArray = "text='%.60s'".toByteArray(Charsets.US_ASCII)
    val PATCHED: ByteArray = "text='%.0s' ".toByteArray(Charsets.US_ASCII)

    init {
        check(ORIGINAL.size == PATCHED.size) { "the patch must keep the byte length" }
    }

    /** How many times [needle] occurs in [bytes] (non-overlapping, scanning from the left). */
    fun count(
        bytes: ByteArray,
        needle: ByteArray,
    ): Int {
        var found = 0
        var from = 0
        while (true) {
            val at = indexOf(bytes, needle, from)
            if (at < 0) return found
            found++
            from = at + needle.size
        }
    }

    /**
     * A copy of [bytes] with the one [ORIGINAL] rewritten to [PATCHED]. Fails (IllegalStateException,
     * naming [label]) unless [ORIGINAL] occurs exactly once.
     */
    fun patch(
        bytes: ByteArray,
        label: String,
    ): ByteArray {
        val found = count(bytes, ORIGINAL)
        check(found == 1) {
            "$label: expected the bytes text='%.60s' exactly once to patch, found $found. " +
                "The soniqo AAR changed (or was already patched): look at it again, see radio/speech/UPSTREAM.md."
        }
        val out = bytes.copyOf()
        PATCHED.copyInto(out, indexOf(bytes, ORIGINAL, 0))
        return out
    }

    /** Fails unless [bytes] has no [ORIGINAL] and exactly one [PATCHED]: the check on a finished APK. */
    fun requirePatched(
        bytes: ByteArray,
        label: String,
    ) {
        val original = count(bytes, ORIGINAL)
        val patched = count(bytes, PATCHED)
        check(original == 0 && patched == 1) {
            "$label: expected text='%.0s' once and text='%.60s' not at all (it would log transcripts), " +
                "found $patched and $original."
        }
    }

    private fun indexOf(
        bytes: ByteArray,
        needle: ByteArray,
        from: Int,
    ): Int {
        var i = from
        val last = bytes.size - needle.size
        while (i <= last) {
            var j = 0
            while (j < needle.size && bytes[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }
}
