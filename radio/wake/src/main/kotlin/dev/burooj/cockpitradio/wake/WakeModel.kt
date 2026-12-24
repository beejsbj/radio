package dev.burooj.cockpitradio.wake

import android.content.Context
import audio.soniqo.speech.KeywordPhrase
import audio.soniqo.speech.KeywordSpotter
import audio.soniqo.speech.KeywordSpotterConfig
import java.io.File

/** The model that hears names. It comes inside the app, but the native code wants real files. */
class WakeModel private constructor(
    private val dir: File,
    val spelling: WakeSpelling,
) {
    fun open(phrases: List<KeywordPhrase>): KeywordSpotter = KeywordSpotter(KeywordSpotterConfig(dir.path, phrases, SEARCH_WIDTH))

    companion object {
        /** Change this with the files in assets/wake. */
        private const val VERSION = "gigaspeech-3.3M-int8-2"
        private const val ASSETS = "wake"

        /** On the S10, the default of 4 heard 100 of 224 recorded names and this 188, for the same work. */
        private const val SEARCH_WIDTH = 16

        /** Slow the first time: call it off the main thread. */
        fun load(context: Context): WakeModel {
            val dir = File(context.noBackupFilesDir, "wake/$VERSION")
            if (!dir.isDirectory) {
                dir.parentFile?.deleteRecursively()
                val half = File(context.noBackupFilesDir, "wake/$VERSION.part").apply { mkdirs() }
                for (name in context.assets.list(ASSETS).orEmpty()) {
                    context.assets.open("$ASSETS/$name").use { from -> File(half, name).outputStream().use(from::copyTo) }
                }
                check(half.renameTo(dir)) { "couldn't unpack the wake model" }
            }
            return WakeModel(dir, WakeSpelling.parse(File(dir, "pieces.txt").readText()))
        }
    }
}
