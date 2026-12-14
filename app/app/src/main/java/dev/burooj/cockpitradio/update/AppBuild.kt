package dev.burooj.cockpitradio.update

import java.io.File

/** A Radio build the backend offers: what `GET /app/latest` says (contract v0, T-235). */
data class AppBuild(
    val versionCode: Long,
    val versionName: String,
    /** The full commit the build was made from. */
    val sha: String,
    /** The APK's SHA-256, lower-case hex. The download is checked against it. */
    val sha256: String,
    val size: Long,
    val summary: String,
) {
    /** What Burooj sees: the commit, as `git log` shows it. */
    val shortSha: String get() = sha.take(7)
}

/** Where Radio finds out about newer builds of itself, and gets them. */
interface UpdateSource {
    /** The newest published build, or null when nothing has been published yet. */
    suspend fun latestBuild(): AppBuild?

    /**
     * Streams [build]'s APK into [into], reporting the bytes copied so far. The caller checks what
     * arrives; this only moves bytes. Throws [dev.burooj.cockpitradio.backend.BackendException].
     */
    suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit)
}

/**
 * Why an update did not happen, in words Burooj can act on. [message] is what the screen shows;
 * nothing here quotes a stack trace or a status code.
 */
sealed class UpdateFailure(val message: String) {
    class Unreachable : UpdateFailure("Radio can't reach the update server. Check that Tailscale is on, then try again.")
    class KeyRefused : UpdateFailure("The backend refused Radio's device key, so Radio can't ask it for updates.")
    class Backend(detail: String) : UpdateFailure("The update server answered with an error: $detail")
    class Corrupt(expected: String, actual: String) : UpdateFailure(
        "The download didn't match what was published (expected checksum ${expected.take(10)}…, got ${actual.take(10)}…). " +
            "Radio threw it away and installed nothing. Try again.",
    )
    class WrongSize(expected: Long, actual: Long) : UpdateFailure(
        if (actual > expected) {
            "The download was bigger than the $expected bytes published. Radio threw it away and installed nothing. Try again."
        } else {
            "The download was $actual bytes but $expected were published. Radio threw it away and installed nothing. Try again."
        },
    )

    /** Android never said how the install went, or Burooj never answered its confirmation. */
    class TimedOut(confirming: Boolean) : UpdateFailure(
        if (confirming) {
            "The update was waiting for you to confirm it, and nobody did, so Radio cancelled it and installed nothing. Try again when you're ready."
        } else {
            "Android didn't answer after Radio handed it the update, so Radio gave up and installed nothing. Try again."
        },
    )
    class Storage(detail: String?) : UpdateFailure("Radio couldn't save the update on the phone${detail?.let { " ($it)" } ?: ""}. Free some space and try again.")
    /** Burooj, or Google Play Protect's scan screen, declined the install: nothing is wrong, nothing was installed. */
    class Declined : UpdateFailure("Install cancelled. Tap Try again to install it.")
    class InstallRefused(message: String) : UpdateFailure(message)

    /** A call began while the update was being copied: nothing was committed, and the update waits for the call to end. */
    class CallStarted : UpdateFailure("A call started, so Radio held the update until it ends.")
}
