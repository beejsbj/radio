package dev.burooj.cockpitradio.termux

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_MINUTE = 60_000L

/**
 * Manages running and recently finished Termux SSH processes with bounded streaming output,
 * paged reads with long-polling (`waitMs`), per-process timeouts, and real remote cancellation.
 * Matches the shape and semantics of the base app's `ShellProcessManager`.
 */
class TermuxProcessManager(
    private val backend: TermuxSshBackend,
    private val config: TermuxConfig = TermuxConfig(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val nextId = AtomicInteger(1)
    private val lock = Any()
    private val processes = LinkedHashMap<Int, Entry>()

    private class Entry(
        val id: Int,
        val command: String,
        val startedAtMs: Long,
        val buffer: TermuxOutputBuffer,
    ) {
        val killSignal = AtomicBoolean(false)
        val version = AtomicLong(0L)
        val done = CompletableDeferred<Unit>()

        @Volatile
        var state: TermuxProcessState = TermuxProcessState.RUNNING

        @Volatile
        var exitCode: Int? = null

        @Volatile
        var failure: String? = null

        @Volatile
        var endedAtMs: Long? = null

        @Volatile
        var killer: (suspend () -> Unit)? = null

        @Volatile
        var job: Job? = null

        val waiterLock = Any()

        @Volatile
        var waiter: CompletableDeferred<Unit> = CompletableDeferred()

        fun notifyChange() {
            val completed =
                synchronized(waiterLock) {
                    version.incrementAndGet()
                    val current = waiter
                    waiter = CompletableDeferred()
                    current
                }
            completed.complete(Unit)
        }

        fun waiterIfStillEmpty(
            offset: Long,
            expectedState: TermuxProcessState,
        ): CompletableDeferred<Unit>? =
            synchronized(waiterLock) {
                if (state == expectedState && buffer.totalBytes() == offset) waiter else null
            }

        fun snapshot(): TermuxProcessSnapshot =
            TermuxProcessSnapshot(
                id = id,
                command = command,
                state = state,
                exitCode = exitCode,
                failure = failure,
                startedAtMs = startedAtMs,
                endedAtMs = endedAtMs,
                totalBytes = buffer.totalBytes(),
            )
    }

    /**
     * Starts [request] and waits up to [waitMs] for it to finish. If [waitMs] elapses while it is
     * still running, returns its current snapshot and first page of output so callers can stream
     * further output via [page] or stop it via [killAndAwait].
     */
    suspend fun startAndAwait(
        request: TermuxExecRequest,
        waitMs: Long,
        maxBytes: Int = config.outputPerCallBytes,
    ): TermuxProcessPage {
        val entry = startEntry(request)
        if (waitMs > 0L) {
            withTimeoutOrNull(waitMs) { entry.done.await() }
        }
        return readPage(entry, offset = 0L, maxBytes = maxBytes)
    }

    /**
     * Same as [startAndAwait], except if the caller's coroutine is cancelled while waiting for a
     * foreground command to finish, the remote process group is actively killed before rethrowing.
     */
    suspend fun runForeground(
        request: TermuxExecRequest,
        waitMs: Long,
        maxBytes: Int = config.outputPerCallBytes,
    ): TermuxProcessPage {
        val entry = startEntry(request)
        return try {
            if (waitMs > 0L) {
                withTimeoutOrNull(waitMs) { entry.done.await() }
            }
            readPage(entry, offset = 0L, maxBytes = maxBytes)
        } catch (e: CancellationException) {
            // Caller cancelled the MCP request: stop the remote process group too.
            killEntry(entry, DEFAULT_KILL_SETTLE_MS)
            throw e
        }
    }

    /**
     * Reads output of [processId] from [offset], optionally waiting up to [waitMs] for new bytes
     * or process completion before returning.
     */
    suspend fun page(
        processId: Int,
        offset: Long,
        waitMs: Long,
        maxBytes: Int = config.outputPerCallBytes,
    ): TermuxProcessPage {
        val entry = getEntry(processId)
        if (offset < 0L || offset > entry.buffer.totalBytes()) {
            throw TermuxException(
                "offset $offset is outside 0..${entry.buffer.totalBytes()} for process_id $processId",
            )
        }
        if (waitMs > 0L) {
            val deadline = clockMs() + waitMs
            while (true) {
                val signal = entry.waiterIfStillEmpty(offset, TermuxProcessState.RUNNING) ?: break
                val remaining = deadline - clockMs()
                if (remaining <= 0L) break
                withTimeoutOrNull(remaining) { signal.await() }
            }
        }
        return readPage(entry, offset = offset, maxBytes = maxBytes)
    }

    suspend fun killAndAwait(
        processId: Int,
        settleMs: Long = DEFAULT_KILL_SETTLE_MS,
    ): TermuxProcessSnapshot {
        val entry = getEntry(processId)
        return killEntry(entry, settleMs)
    }

    fun list(): List<TermuxProcessSnapshot> =
        synchronized(lock) {
            processes.values.map { it.snapshot() }
        }

    suspend fun stopAll(settleMs: Long = DEFAULT_KILL_SETTLE_MS) {
        val running =
            synchronized(lock) {
                processes.values.filter { it.state == TermuxProcessState.RUNNING }
            }
        for (entry in running) {
            killEntry(entry, settleMs)
        }
        backend.close()
    }

    private fun startEntry(request: TermuxExecRequest): Entry {
        val id = nextId.getAndIncrement()
        val entry =
            Entry(
                id = id,
                command = request.command,
                startedAtMs = clockMs(),
                buffer = TermuxOutputBuffer(config.outputBufferBytes),
            )
        synchronized(lock) {
            processes[id] = entry
            pruneFinishedLocked()
        }
        val timeoutMs = request.timeoutMinutes.toLong() * MILLIS_PER_MINUTE
        val job =
            scope.launch(Dispatchers.IO) {
                try {
                    val outcome =
                        withTimeout(timeoutMs) {
                            backend.executeStreaming(
                                request = request,
                                buffer = entry.buffer,
                                onOutputAppended = { entry.notifyChange() },
                                killSignal = entry.killSignal,
                                onHandleReady = { killer -> entry.killer = killer },
                            )
                        }
                    finish(
                        entry = entry,
                        state =
                            when {
                                outcome.killed || entry.killSignal.get() -> TermuxProcessState.KILLED
                                outcome.failure != null -> TermuxProcessState.FAILED
                                else -> TermuxProcessState.EXITED
                            },
                        exitCode = outcome.exitCode,
                        failure = outcome.failure,
                    )
                } catch (_: TimeoutCancellationException) {
                    entry.killSignal.set(true)
                    runCatching { entry.killer?.invoke() }
                    finish(
                        entry = entry,
                        state = TermuxProcessState.KILLED,
                        exitCode = null,
                        failure = "Timed out after ${request.timeoutMinutes} minute(s)",
                    )
                } catch (e: CancellationException) {
                    entry.killSignal.set(true)
                    runCatching { entry.killer?.invoke() }
                    finish(entry, TermuxProcessState.KILLED, null, null)
                    throw e
                } catch (e: Exception) {
                    finish(
                        entry = entry,
                        state = TermuxProcessState.FAILED,
                        exitCode = null,
                        failure = e.message ?: e::class.simpleName,
                    )
                }
            }
        entry.job = job
        // Guarantee terminal finalization even if cancelled before the coroutine's first dispatch.
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                finish(entry, TermuxProcessState.KILLED, null, null)
            }
        }
        return entry
    }

    private suspend fun killEntry(
        entry: Entry,
        settleMs: Long,
    ): TermuxProcessSnapshot {
        if (entry.state == TermuxProcessState.RUNNING) {
            entry.killSignal.set(true)
            val killer = entry.killer
            if (killer != null) {
                runCatching { killer() }
            }
            entry.job?.cancel()
            withTimeoutOrNull(settleMs) { entry.done.await() }
        }
        return entry.snapshot()
    }

    private fun finish(
        entry: Entry,
        state: TermuxProcessState,
        exitCode: Int?,
        failure: String?,
    ) {
        synchronized(lock) {
            if (entry.endedAtMs != null) return
            entry.exitCode = exitCode
            entry.failure = failure
            entry.endedAtMs = clockMs()
            // Publish terminal state after metadata so lock-free readers never observe null metadata.
            entry.state = state
            pruneFinishedLocked()
        }
        entry.notifyChange()
        entry.done.complete(Unit)
    }

    private fun pruneFinishedLocked() {
        val finished = processes.values.filter { it.state != TermuxProcessState.RUNNING }
        val excess = finished.size - config.maxFinishedProcesses
        if (excess > 0) {
            finished.take(excess).forEach { processes.remove(it.id) }
        }
    }

    private fun getEntry(processId: Int): Entry =
        synchronized(lock) {
            processes[processId] ?: throw TermuxProcessNotFoundException(processId)
        }

    private fun readPage(
        entry: Entry,
        offset: Long,
        maxBytes: Int,
    ): TermuxProcessPage {
        // Capture coherent snapshot before reading the buffer so a terminal state is never paired
        // with an earlier output chunk that omitted the final bytes.
        val snap = synchronized(lock) { entry.snapshot() }
        val growing = snap.state == TermuxProcessState.RUNNING
        val chunk = entry.buffer.read(offset, maxBytes, growing)
        return TermuxProcessPage(snap, chunk)
    }
}
