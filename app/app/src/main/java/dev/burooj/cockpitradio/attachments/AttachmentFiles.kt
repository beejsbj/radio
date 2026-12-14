package dev.burooj.cockpitradio.attachments

import java.io.File
import java.util.UUID

/**
 * Where Radio keeps the files that wait to be sent: one flat folder in the app's private storage. A file
 * is here only until the backend has its message (the store deletes it then) or Burooj removes it from the
 * draft; [sweep] removes any that neither a queued message nor the draft holds.
 */
class AttachmentFiles(private val dir: File, private val clock: () -> Long = System::currentTimeMillis) {
    /** A new, empty file to write one attachment into. The name is random: nothing of Burooj's file name is in the path. */
    fun newFile(): File {
        dir.mkdirs()
        return File(dir, UUID.randomUUID().toString())
    }

    /**
     * Deletes every file that no queued message holds ([keep]) and that is older than [graceMillis]. The grace
     * leaves a file that is being copied, or sits in an open draft, alone. Returns how many it deleted.
     */
    fun sweep(keep: Set<String>, graceMillis: Long = HOUR): Int {
        val now = clock()
        var deleted = 0
        dir.listFiles().orEmpty().forEach { file ->
            if (file.path !in keep && now - file.lastModified() > graceMillis && file.delete()) deleted++
        }
        return deleted
    }

    private companion object {
        const val HOUR = 60 * 60 * 1000L
    }
}
