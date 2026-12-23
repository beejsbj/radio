package dev.burooj.cockpitradio.termux

const val DEFAULT_TERMUX_PORT = 8022
const val DEFAULT_TERMUX_USER = "termux"
const val DEFAULT_TERMUX_HOME = "/data/data/com.termux/files/home"
const val DEFAULT_TERMUX_PREFIX = "/data/data/com.termux/files/usr"
const val TERMUX_BACKEND_WIRE_NAME = "termux_ssh"

const val TERMUX_BYTES_PER_KIB = 1024
const val DEFAULT_FOREGROUND_WAIT_SECONDS = 90
const val DEFAULT_BACKGROUND_TIMEOUT_MINUTES = 30
const val MAX_BACKGROUND_TIMEOUT_MINUTES = 120
const val DEFAULT_OUTPUT_BUFFER_BYTES = 1024 * TERMUX_BYTES_PER_KIB
const val DEFAULT_OUTPUT_PER_CALL_BYTES = 64 * TERMUX_BYTES_PER_KIB
const val DEFAULT_MAX_FINISHED_PROCESSES = 32
const val DEFAULT_FILE_READ_MAX_BYTES = 256 * TERMUX_BYTES_PER_KIB
const val DEFAULT_FILE_WRITE_MAX_BYTES = 4 * 1024 * TERMUX_BYTES_PER_KIB
const val DEFAULT_KILL_SETTLE_MS = 2_000L

enum class TermuxProcessState(
    val wireName: String,
) {
    RUNNING("running"),
    EXITED("exited"),
    KILLED("killed"),
    FAILED("failed"),
}

data class TermuxOutputChunk(
    val text: String,
    val startOffset: Long,
    val nextOffset: Long,
    val droppedBytes: Long,
    val totalBytes: Long,
)

data class TermuxProcessSnapshot(
    val id: Int,
    val command: String,
    val state: TermuxProcessState,
    val exitCode: Int?,
    val failure: String?,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val totalBytes: Long,
    val backend: String = TERMUX_BACKEND_WIRE_NAME,
)

data class TermuxProcessPage(
    val snapshot: TermuxProcessSnapshot,
    val chunk: TermuxOutputChunk,
)

data class TermuxExecRequest(
    val command: String,
    val workdir: String? = null,
    val envs: Map<String, String> = emptyMap(),
    val timeoutMinutes: Int = DEFAULT_BACKGROUND_TIMEOUT_MINUTES,
)

data class TermuxConfig(
    val port: Int = DEFAULT_TERMUX_PORT,
    val username: String = DEFAULT_TERMUX_USER,
    val connectTimeoutMs: Int = 3_000,
    val sshdStartPollTimeoutMs: Long = 8_000L,
    val authRetryPollTimeoutMs: Long = 4_000L,
    val pollIntervalMs: Long = 250L,
    val foregroundWaitSeconds: Int = DEFAULT_FOREGROUND_WAIT_SECONDS,
    val outputBufferBytes: Int = DEFAULT_OUTPUT_BUFFER_BYTES,
    val outputPerCallBytes: Int = DEFAULT_OUTPUT_PER_CALL_BYTES,
    val maxFinishedProcesses: Int = DEFAULT_MAX_FINISHED_PROCESSES,
    val useSetsid: Boolean = true,
)

data class TermuxPinnedHostKey(
    val type: String,
    val encodedKeyBase64: String,
    val fingerprintSha256: String,
)

data class TermuxFileReadResult(
    val path: String,
    val content: String,
    val offsetBytes: Long,
    val nextOffsetBytes: Long,
    val totalBytes: Long,
    val hasMore: Boolean,
)

data class TermuxFileWriteResult(
    val path: String,
    val bytesWritten: Long,
    val appended: Boolean,
)

data class TermuxSetupStatus(
    val termuxInstalled: Boolean,
    val runCommandPermissionGranted: Boolean,
    val appPackageName: String,
)

sealed interface TermuxRunCommandResult {
    data object Dispatched : TermuxRunCommandResult

    data class Failed(
        val reason: String,
    ) : TermuxRunCommandResult
}

open class TermuxException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class TermuxHostKeyMismatchException(
    val hostId: String,
    val pinnedFingerprint: String,
    val presentedFingerprint: String,
    message: String,
) : TermuxException(message)

class TermuxSetupException(
    message: String,
    cause: Throwable? = null,
) : TermuxException(message, cause)

class TermuxProcessNotFoundException(
    val processId: Int,
) : TermuxException("No Termux process with process_id $processId")
