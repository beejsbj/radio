package dev.burooj.cockpitradio.attachments

/** The result of copying one chosen or shared file into Radio's own storage. */
sealed interface StageResult {
    data class Staged(val attachment: StagedAttachment) : StageResult

    /** [reason] is for Burooj, in plain words. */
    data class Refused(val reason: String) : StageResult
}

/**
 * Copies what Burooj chose (a picker's result, a camera shot, a shared file) into Radio's own storage, as a
 * [StagedAttachment]. Copying at once matters: a share's permission to read the source ends with the share.
 * Photos are re-encoded as JPEG no larger than 2048 pixels on a side, which also drops the location and
 * camera details their metadata carries (T-223).
 */
fun interface AttachmentStager {
    suspend fun stage(source: String): StageResult

    companion object {
        /** For callers that attach nothing (tests, previews). */
        val None = AttachmentStager { StageResult.Refused("This build can't attach files.") }
    }
}
