package dev.burooj.cockpitradio.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * T-220: "with no headset and the default setting the microphone is not captured at all" holds by
 * construction only while nothing else in Radio can open it. This reads every source Radio ships
 * (`:app`, `:call`, `:speech`; Kotlin and Java) for each way Android lets an app record: [android.media.AudioRecord],
 * [android.media.MediaRecorder], [android.speech.SpeechRecognizer], and a [android.speech.RecognitionService].
 * Each place that does is listed below with the reason it is allowed. A new one fails this test until someone
 * argues for it here.
 */
class MicCaptureSitesTest {
    /** The module directories, from `app/app` where Gradle runs the tests. */
    private val roots = listOf("src/main", "../call/src/main", "../speech/src/main")

    private val ways = mapOf(
        "AudioRecord" to Regex("""\bAudioRecord(\.Builder)?\s*\("""),
        "MediaRecorder" to Regex("""\bMediaRecorder\s*\("""),
        "SpeechRecognizer" to Regex("""createSpeechRecognizer|createOnDeviceSpeechRecognizer"""),
        "RecognitionService" to Regex(""":\s*RecognitionService\s*\(|\bextends\s+RecognitionService\b"""),
    )

    /** file name to (ways it records, why that is allowed). */
    private val allowed = mapOf(
        "VoiceFront.kt" to (setOf("AudioRecord") to "the call's own microphone, opened only while a call runs"),
        "MicCapture.kt" to (setOf("AudioRecord") to "wake listening's microphone, opened only by WakeListener when ListeningPolicy says so"),
        "OwnVoiceEnrolment.kt" to (setOf("AudioRecord") to
            "T-216: records Burooj reading a passage once, only while he is on the Feel page's \"Your voice\" section and has asked it to; the reading stays in memory and becomes a print"),
        "SpeechRecognitionService.kt" to (setOf("AudioRecord", "RecognitionService") to
            "soniqo's recognition service, copied into :speech; Radio's manifests do not declare it (checked below), so nothing can bind or start it"),
    )

    private fun sources(): List<File> = roots.flatMap { root ->
        File(root).walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
    }

    @Test
    fun `every place that can record is one the project has argued for`() {
        val found = sources().mapNotNull { file ->
            val text = file.readText()
            val hits = ways.filterValues { it.containsMatchIn(text) }.keys
            if (hits.isEmpty()) null else file.name to hits
        }.sortedBy { it.first }

        assertEquals(allowed.map { it.key to it.value.first }.sortedBy { it.first }, found)
    }

    @Test
    fun `the scan reads all three modules`() {
        val files = sources()
        assertFalse("no :app sources found; is the working directory app/app?", files.none { "/app/src/main/" in it.canonicalPath })
        assertFalse(":call not scanned", files.none { "/call/src/main/" in it.canonicalPath })
        assertFalse(":speech not scanned", files.none { "/speech/src/main/" in it.canonicalPath })
    }

    @Test
    fun `the recognition service in speech is declared by no manifest, so it can never be started`() {
        val manifests = listOf("src/main/AndroidManifest.xml", "../speech/src/main/AndroidManifest.xml", "../call/src/main/AndroidManifest.xml")
            .map(::File).filter { it.isFile }
        val declared = manifests.filter { m -> m.readText().let { "RecognitionService" in it || "recognition_service" in it } }

        assertEquals(emptyList<File>(), declared)
    }

    @Test
    fun `only the wake service's listener opens a wake capture`() {
        val openers = sources().filter { Regex("""MicCapture\.open\(""").containsMatchIn(it.readText()) }.map { it.name }.sorted()
        assertEquals(listOf("WakeService.kt"), openers)
    }
}
