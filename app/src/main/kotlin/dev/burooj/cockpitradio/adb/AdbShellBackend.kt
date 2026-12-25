package dev.burooj.cockpitradio.adb

import android.util.Log
import com.danielealbano.androidremotecontrolmcp.services.shell.ShellBackend
import com.danielealbano.androidremotecontrolmcp.services.shell.ShellBackendKind
import com.danielealbano.androidremotecontrolmcp.services.shell.ShellExit
import com.danielealbano.androidremotecontrolmcp.services.shell.SpawnedShell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

private const val TAG = "RadioAdbShell"
private const val PIPE_BUFFER_BYTES = 64 * 1024
private const val KILL_TIMEOUT_MS = 5_000L

interface AdbStatusProvider {
    fun availability(): AdbAvailability
}

@Singleton
class AdbStatusProviderImpl
    @Inject
    constructor(
        private val adbClientManager: AdbClientManager,
    ) : AdbStatusProvider {
        override fun availability(): AdbAvailability = adbClientManager.availability()
    }

interface AdbShell : ShellBackend

/**
 * Runs [script], then stops what it left running in its process group. adbd reports the end only once nobody holds
 * the output any more, so without this `sleep 300 &` would take 300 seconds here and none in the app's own shell.
 */
internal fun endWithCommand(script: String): String =
    // The script becomes a process group of its own (setsid), under the id of this background job.
    "(\n$script\n) & job=\$!; wait \$job; code=\$?; kill -9 -\$job 2>/dev/null; exit \$code"

@Singleton
class AdbShellBackend
    @Inject
    constructor(
        private val adbClientManager: AdbClientManager,
    ) : AdbShell {
        override val kind: ShellBackendKind = ShellBackendKind.ADB

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val activeStreams = ConcurrentHashMap<Int, ShellV2Stream>()

        override suspend fun spawn(
            processId: Int,
            script: String,
        ): SpawnedShell {
            val stream =
                try {
                    adbClientManager.openShell(endWithCommand(script))
                } catch (e: AdbOutcomeUnknownException) {
                    // Not "could not start": it may have. Report it as ended, with no exit code.
                    return SpawnedShell(
                        ByteArrayInputStream(ByteArray(0)),
                        CompletableDeferred(ShellExit(null, e.message)),
                    ) {}
                }
            activeStreams[processId] = stream
            val pipeIn = PipedInputStream(PIPE_BUFFER_BYTES)
            val pipeOut = PipedOutputStream(pipeIn)
            val exit = CompletableDeferred<ShellExit>()

            thread(isDaemon = true, name = "radio-adb-pump-$processId") {
                var result: ShellExit? = null
                try {
                    while (true) {
                        when (val packet = stream.read()) {
                            is ShellV2Packet.StdOut -> {
                                if (packet.payload.isNotEmpty()) {
                                    pipeOut.write(packet.payload)
                                    pipeOut.flush()
                                }
                            }

                            is ShellV2Packet.StdError -> {
                                if (packet.payload.isNotEmpty()) {
                                    pipeOut.write(packet.payload)
                                    pipeOut.flush()
                                }
                            }

                            is ShellV2Packet.Exit -> {
                                result = ShellExit(packet.exitCode)
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!exit.isCompleted) {
                        result = ShellExit(null, e.message ?: e.javaClass.simpleName)
                    }
                } finally {
                    activeStreams.remove(processId, stream)
                    runCatching { pipeOut.close() }
                    runCatching { stream.close() }
                    exit.complete(result ?: ShellExit(null, "ADB stream closed"))
                }
            }

            return SpawnedShell(pipeIn, exit) { pgid ->
                activeStreams.remove(processId)?.let { runCatching { it.close() } }
                // Also after the command ended: this is how its background children are stopped. Usually
                // there are none, and then kill has nothing to do, which is not a failure.
                if (pgid != null) {
                    scope.launch {
                        val kill = "kill -9 -$pgid 2>/dev/null || true"
                        // Tidying up must not reconnect: that could switch Wireless debugging back on.
                        // shortcut: a command whose connection dropped may run on after Radio lists it as ended.
                        // If that ever matters, remember its group and kill it after the next ordinary connect.
                        runCatching {
                            adbClientManager.runShell(kill, timeoutMs = KILL_TIMEOUT_MS, onlyIfConnected = true)
                        }.onFailure { Log.d(TAG, "ADB could not kill pgid $pgid: ${it.message}") }
                    }
                }
            }
        }

        override suspend fun release(processId: Int) {
            activeStreams.remove(processId)?.let { runCatching { it.close() } }
        }

        override fun releaseAll() {
            val all = activeStreams.values.toList()
            activeStreams.clear()
            all.forEach { runCatching { it.close() } }
        }
    }
