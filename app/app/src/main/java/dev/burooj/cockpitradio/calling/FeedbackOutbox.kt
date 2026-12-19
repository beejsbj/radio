package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.backend.FeedbackQueueCodec
import dev.burooj.cockpitradio.backend.FeedbackQueueCodec.Stored
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.hasT310Fields
import dev.burooj.cockpitradio.backend.inT214Shape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext

/** A feedback record Burooj can see the fate of: the spoken marker and the after-call tap. */
enum class FeedbackKind { Marker, Tap }

/** Where a record stands: [Pending] until the intake keeps it; then [Received], or [Failed] when it never will. */
enum class FeedbackState { Pending, Received, Failed }

/** What the outbox says about one marker or tap. No words, no times, no settings: the id, its kind and its state. */
data class FeedbackStatus(val recordId: String, val kind: FeedbackKind, val state: FeedbackState)

/** What [FeedbackOutbox.enqueue] did with a record. */
enum class Enqueued {
    /** Written to disk, atomically, before the call returned: it is sent, and survives the process dying. */
    Saved,

    /** The disk refused it. It is held in memory, sent and retried while the process lives, and written again
     *  once the disk takes it. A process death before then loses it. */
    KeptInMemory,

    /** That record id is already pending, or settled and still remembered: nothing changed, nothing sent again. */
    AlreadyHere,

    /** Not allowed in the outbox, and nothing was kept: a marker holding any transcript line, a field that is not
     *  an id, a number, a time or one of the contract's names, or a record over the intake's size cap. */
    Refused,

    /** [FeedbackOutbox.maxPending] records wait, and none of them is a timings record to give way. */
    Full,
}

/**
 * Feedback waiting for the backend (T-394): a FIFO of [FeedbackRecord] markers, taps and timings that
 * survives the process dying, so a mark made while bjslab can't be reached is still delivered, up to
 * [maxAgeMs] (24 hours) later. It keeps metadata only: a [FeedbackRecord.Marker] with any transcript
 * is refused, every field is held to an allowlist ([FeedbackQueueCodec]), and what the disk and the
 * logs hold carries no words, audio or settings beyond the contract's Feel names.
 *
 * - **One file per record** in [directory], which the outbox owns: give it a private subdirectory of
 *   the app's no-backup storage, scoped to the pairing, so another pairing never sees these records.
 *   [enqueue] writes the file (temp file, fsync, atomic rename) before it returns. A file that can't
 *   be read back is deleted, so one bad entry never costs the others.
 * - **Sending** is one coroutine in [scope] that sends the oldest record first, with [Backend.sendFeedback],
 *   and sends again with the same record id after anything retryable (a lost answer included: the intake
 *   keeps each record id once). A network failure pauses every record, [retryAfterMs] by [retryAfterMs],
 *   the last delay repeating; another retryable failure delays only that record. There is no recurring
 *   job: [retryNow] is how the app, once active, asks again at once.
 * - **Metadata goes at once**, the moment a record is received, refused for good, or [maxAgeMs] old: a
 *   timings record is deleted; a marker or tap becomes a few bytes of status (id, kind, outcome), kept
 *   [statusKeepMs] and shown in [statuses]. Timings never appear in [statuses], so an automatic record
 *   can never replace the status of a mark Burooj made.
 * - The legacy fallback is kept: an intake from before T-310 that names unknown fields
 *   (400) is sent the T-214 shape, and the outbox remembers that, also across a restart.
 *
 * Statuses past [statusKeepMs] are dropped when the outbox next does anything: an [enqueue], a [retryNow]
 * (call it when the app comes to the foreground), or a send. A record waits at most [maxAgeMs], so a
 * test that leaves one pending should move time with `advanceTimeBy`: `advanceUntilIdle` runs the 24 hours.
 *
 * Thread-safe: [enqueue] and [retryNow] may be called from any thread, and do blocking file work for a
 * few kilobytes, so call them off the main thread if StrictMode matters. Construction reads [directory]
 * the same way. [io] is where the sending coroutine does its file work.
 */
class FeedbackOutbox(
    private val directory: File,
    private val backend: Backend,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val retryAfterMs: List<Long> = DEFAULT_RETRY_AFTER_MS,
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val statusKeepMs: Long = STATUS_KEEP_MS,
    val maxPending: Int = MAX_PENDING,
    private val maxStatuses: Int = MAX_STATUSES,
    private val io: CoroutineContext = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private class Live(val record: FeedbackRecord, var queuedAt: Long, var legacy: Boolean) {
        val id get() = record.recordId
        // A failed rewrite leaves the previous shape on disk. Only null means there is no file.
        var savedLegacy: Boolean? = null
        val onDisk get() = savedLegacy != null
        var attempts = 0
        var notBefore = 0L
        var unexplained = 0
    }

    private class Done(val id: String, val kind: FeedbackKind, val received: Boolean, var queuedAt: Long, var settledAt: Long)

    private sealed interface Step {
        class Send(val live: Live) : Step
        class Wait(val ms: Long) : Step
        object Finished : Step
    }

    private val lock = ReentrantLock()
    private val pending = LinkedHashMap<String, Live>()
    private val settled = LinkedHashMap<String, Done>()

    /** Ids whose file still holds metadata that should be gone (the disk refused the cleanup): tried again. */
    private val stale = HashSet<String>()
    private var lastQueuedAt = 0L
    private var pausedUntil = 0L
    private var outageSteps = 0
    private var pump: Job? = null
    private var sending: Live? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _statuses = MutableStateFlow<List<FeedbackStatus>>(emptyList())

    /** Markers and taps, oldest first: pending ones, and the ones settled in the last [statusKeepMs]. */
    val statuses: StateFlow<List<FeedbackStatus>> = _statuses.asStateFlow()

    init {
        require(retryAfterMs.isNotEmpty()) { "at least one retry delay" }
        lock.withLock {
            recover()
            housekeeping(clock())
            publish()
            ensurePump()
        }
    }

    /**
     * Keeps [record] until the intake does. The record is copied through the allowlist first, so what is
     * stored, and sent, is exactly its wire shape. Returns at once, after the file is written.
     */
    fun enqueue(record: FeedbackRecord): Enqueued {
        val clean = FeedbackQueueCodec.accept(record)?.takeIf { CallFeedback.fits(it) }
        if (clean == null) {
            log("feedback: a ${FeedbackCodec.kind(record)} record was refused by the outbox")
            return Enqueued.Refused
        }
        val result = lock.withLock {
            if (clean.recordId in pending || clean.recordId in settled) return@withLock Enqueued.AlreadyHere
            val now = clock()
            housekeeping(now)
            if (pending.size >= maxPending) {
                val gives = pending.values.firstOrNull { it.record is FeedbackRecord.Timings }
                if (gives == null) {
                    if (clean !is FeedbackRecord.Timings) {
                        lastQueuedAt = maxOf(now, lastQueuedAt + 1)
                        settle(Live(clean, lastQueuedAt, false), false, now, "queue full")
                        housekeeping(now)
                        publish()
                    }
                    return@withLock Enqueued.Full
                }
                settle(gives, received = false, now, "it gave way to a newer record")
            }
            // Strictly later than the last one, so the order they were queued in survives a restart (which sorts by it).
            lastQueuedAt = maxOf(now, lastQueuedAt + 1)
            val live = Live(clean, lastQueuedAt, legacy = false)
            write(live)
            pending[live.id] = live
            publish()
            ensurePump()
            if (live.onDisk) Enqueued.Saved else Enqueued.KeptInMemory
        }
        wake.trySend(Unit)
        return result
    }

    /**
     * Sends what waits now, without the delays: call it when the app comes to the foreground or the network
     * comes back. It also drops statuses and records that have passed their time.
     */
    fun retryNow() {
        lock.withLock {
            pausedUntil = 0
            outageSteps = 0
            pending.values.forEach { it.notBefore = 0; it.attempts = 0 }
            housekeeping(clock())
            publish()
            ensurePump()
        }
        wake.trySend(Unit)
    }

    /** The empty-marker preflight for a words request can recover a lost receipt during backoff. */
    internal fun receivedMarker(id: String) {
        lock.withLock {
            val live = pending[id] ?: return
            if (live.record !is FeedbackRecord.Marker) return
            afterSend(live, failure = null)
        }
        wake.trySend(Unit)
    }

    // --- sending ---

    /** Call with [lock] held. */
    private fun ensurePump() {
        if (pump != null || pending.isEmpty()) return
        val job = scope.launch { drain() }
        pump = job
        job.invokeOnCompletion { lock.withLock {
            if (pump === job) {
                sending = null
                pump = null
            }
        } }
    }

    private suspend fun drain() {
        while (true) {
            when (val step = withContext(io) { lock.withLock { nextStep() } }) {
                Step.Finished -> return
                is Step.Send -> send(step.live)
                is Step.Wait -> withTimeoutOrNull(step.ms) { wake.receive() }
            }
        }
    }

    /** Call with [lock] held. The oldest record that may be sent now, else how long to wait. */
    private fun nextStep(): Step {
        val now = clock()
        housekeeping(now)
        publish()
        pending.values.firstOrNull { now >= maxOf(it.notBefore, pausedUntil) }?.let {
            sending = it
            return Step.Send(it)
        }
        if (pending.isEmpty()) {
            // Decided under the lock, so an enqueue after this starts a new pump instead of counting on this one.
            pump = null
            return Step.Finished
        }
        val wakeAt = minOf(
            pending.values.minOf { maxOf(it.notBefore, pausedUntil) },
            pending.values.minOf { it.queuedAt + maxAgeMs },
        )
        return Step.Wait(maxOf(1L, wakeAt - now))
    }

    private suspend fun send(live: Live) {
        val shape = if (live.legacy) live.record.inT214Shape() else live.record
        val failure = try {
            backend.sendFeedback(shape)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        // Even if the scope is cancelled now, the answer already in hand is recorded: its metadata goes at once.
        withContext(io + NonCancellable) { lock.withLock { afterSend(live, failure) } }
    }

    /** Call with [lock] held. */
    private fun afterSend(live: Live, failure: Exception?) {
        if (sending === live) sending = null
        if (pending[live.id] !== live) return // gave way or was confirmed by the words preflight
        val now = clock()
        val kind = FeedbackCodec.kind(live.record)
        if (failure == null) {
            outageSteps = 0
            pausedUntil = 0
            settle(live, received = true, now)
            publish()
            return
        }
        when {
            now - live.queuedAt >= maxAgeMs -> settle(live, received = false, now, "it was a day old")
            // An intake from before T-310 refuses the fields it doesn't name (400, saying so). Send the record
            // again, at once, as T-214 shaped it, and remember that. Any other refusal is not hidden that way.
            failure is BackendException.Http && failure.status == 400 && !live.legacy && live.record.hasT310Fields &&
                failure.message?.contains("fields the contract doesn't name") == true -> {
                log("feedback: the backend refused the $kind record's T-310 fields; sending it without them")
                live.legacy = true
                write(live)
            }
            // Keystore access can fail transiently while the pairing is still present.
            // The plugin also returns 404 when its feedback store is temporarily unavailable.
            failure is BackendException.NoKey || failure is BackendException.Http && failure.status == 404 ->
                live.notBefore = now + delayFor(live.attempts++)
            failure is BackendException && !failure.retryable -> settle(live, received = false, now, "the backend refused it")
            failure is BackendException -> {
                log("feedback: the $kind record is waiting to be sent again (${failure::class.simpleName})")
                if (failure is BackendException.Unreachable) pausedUntil = now + delayFor(outageSteps++)
                else live.notBefore = now + delayFor(live.attempts++)
            }
            // Something nobody named: tried again a few times, in case it was a passing fault of the answer's check.
            else -> {
                if (++live.unexplained >= MAX_UNEXPLAINED) settle(live, received = false, now, "it kept failing (${failure::class.simpleName})")
                else live.notBefore = now + delayFor(live.attempts++)
            }
        }
        publish()
    }

    private fun delayFor(step: Int) = retryAfterMs[minOf(step, retryAfterMs.lastIndex)]

    // --- the one place metadata is let go ---

    /** Call with [lock] held. Ends [live] for good: received, or given up on. Its metadata goes now. */
    private fun settle(live: Live, received: Boolean, now: Long, why: String? = null) {
        pending.remove(live.id)
        val kind = FeedbackCodec.kind(live.record)
        log(if (received) "feedback: the $kind record reached the backend" else "feedback: the $kind record was not kept ($why)")
        val status = when (live.record) {
            is FeedbackRecord.Marker -> FeedbackKind.Marker
            is FeedbackRecord.Tap -> FeedbackKind.Tap
            is FeedbackRecord.Timings -> null
        }
        if (status == null) {
            if (live.onDisk && !delete(live.id)) stale += live.id
            return
        }
        val done = Done(live.id, status, received, live.queuedAt, now)
        settled[live.id] = done
        // The status replaces the file's metadata in one atomic write; if the disk refuses, the file goes instead.
        if (!write(done) && live.onDisk && !delete(live.id)) stale += live.id
    }

    /** Call with [lock] held: expiry, the caps, retention, and what an earlier disk failure left behind. */
    private fun housekeeping(now: Long) {
        // A clock set back must not stretch a record's life (a second of slack keeps the strictly increasing queue times).
        pending.values.forEach { if (it.queuedAt > now + CLOCK_SLACK_MS) it.queuedAt = now }
        settled.values.forEach { if (it.settledAt > now + CLOCK_SLACK_MS) it.settledAt = now }
        // A resume can race the final receipt. Expiry blocks a new attempt, not the one in flight.
        pending.values.filter { it !== sending && now - it.queuedAt >= maxAgeMs }
            .forEach { settle(it, received = false, now, "it was a day old") }
        while (pending.size > maxPending) settle(pending.values.first(), received = false, now, "too many were waiting")
        for (done in settled.values.filter { now - it.settledAt >= statusKeepMs }) forget(done)
        while (settled.size > maxStatuses) forget(settled.values.first())
        pending.values.filter { it.savedLegacy != it.legacy }.forEach { write(it) }
        for (id in stale.toList()) {
            val done = settled[id]
            if (if (done != null) write(done) else delete(id)) stale -= id
        }
    }

    /** Call with [lock] held. */
    private fun forget(done: Done) {
        settled.remove(done.id)
        if (!delete(done.id)) stale += done.id
    }

    // --- the disk ---

    /** Call with [lock] held. Reads [directory]: pending records and statuses come back; anything unreadable goes. */
    private fun recover() {
        val files = directory.listFiles() ?: run { directory.mkdirs(); return }
        val pendingFound = mutableListOf<Live>()
        val settledFound = mutableListOf<Done>()
        var dropped = 0
        for (file in files) {
            when {
                file.name.endsWith(".tmp") -> file.delete() // a write the process died in the middle of
                !file.name.endsWith(".json") -> {}
                else -> {
                    val entry = read(file)
                    when {
                        entry == null || file.name != entry.recordId + ".json" -> { file.delete(); dropped++ }
                        entry is Stored.Pending -> pendingFound += Live(entry.record, entry.queuedAtMs, entry.legacyShape).also { it.savedLegacy = it.legacy }
                        entry is Stored.Settled -> settledFound += Done(
                            entry.recordId,
                            if (entry.kind == "tap") FeedbackKind.Tap else FeedbackKind.Marker,
                            entry.received, entry.queuedAtMs, entry.settledAtMs,
                        )
                    }
                }
            }
        }
        // Sorted by the times on disk; a time ahead of the clock is brought back to it by housekeeping, after.
        pendingFound.sortedWith(compareBy<Live>({ it.queuedAt }, { it.id })).forEach { pending[it.id] = it }
        lastQueuedAt = minOf(clock(), maxOf(pendingFound.maxOfOrNull { it.queuedAt } ?: 0L, settledFound.maxOfOrNull { it.queuedAt } ?: 0L))
        settledFound.sortedWith(compareBy<Done>({ it.settledAt }, { it.id })).forEach { settled[it.id] = it }
        if (dropped > 0) log("feedback: $dropped unreadable outbox ${if (dropped == 1) "entry was" else "entries were"} deleted")
        if (pending.isNotEmpty()) log("feedback: ${pending.size} record(s) waiting from before the process stopped")
    }

    private fun read(file: File): Stored? = try {
        if (file.length() > FeedbackQueueCodec.MAX_ENTRY_BYTES) null else FeedbackQueueCodec.decode(file.readText(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private fun write(live: Live) {
        val entry = Stored.Pending(live.record, live.queuedAt, live.legacy)
        if (writeAtomically(live.id, FeedbackQueueCodec.encode(entry))) live.savedLegacy = live.legacy
    }

    private fun write(done: Done): Boolean = writeAtomically(
        done.id,
        FeedbackQueueCodec.encode(Stored.Settled(done.id, if (done.kind == FeedbackKind.Tap) "tap" else "marker", done.received, done.queuedAt, done.settledAt)),
    )

    /** Temp file, fsync, atomic rename over the old entry: a crash leaves the old entry or the new one, never half. */
    private fun writeAtomically(id: String, text: String): Boolean {
        val tmp = File(directory, "$id.tmp")
        return try {
            directory.mkdirs()
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), File(directory, "$id.json").toPath(), StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (e: Exception) {
            tmp.delete()
            log("feedback: the outbox could not write a record (${e::class.simpleName})")
            false
        }
    }

    private fun delete(id: String): Boolean = try {
        Files.deleteIfExists(File(directory, "$id.json").toPath())
        true
    } catch (e: Exception) {
        false
    }

    /** Call with [lock] held. */
    private fun publish() {
        val live = pending.values.mapNotNull { l ->
            when (l.record) {
                is FeedbackRecord.Marker -> l.queuedAt to FeedbackStatus(l.id, FeedbackKind.Marker, FeedbackState.Pending)
                is FeedbackRecord.Tap -> l.queuedAt to FeedbackStatus(l.id, FeedbackKind.Tap, FeedbackState.Pending)
                is FeedbackRecord.Timings -> null
            }
        }
        val done = settled.values.map { it.queuedAt to FeedbackStatus(it.id, it.kind, if (it.received) FeedbackState.Received else FeedbackState.Failed) }
        _statuses.value = (live + done).sortedBy { it.first }.map { it.second }
    }

    companion object {
        /** Seconds, then minutes, the last repeating: a phone offline for a minute or a day is asked again, rarely. */
        val DEFAULT_RETRY_AFTER_MS = listOf(2_000L, 10_000L, 30_000L, 60_000L, 120_000L, 300_000L)

        /** How long a record waits for the intake before it is let go: its metadata, and its place in line. */
        const val MAX_AGE_MS = 24 * 60 * 60_000L

        /** How long the status of a marker or tap is kept after it was received or given up on. */
        const val STATUS_KEEP_MS = 24 * 60 * 60_000L

        /** At most this many records wait (a few KiB each, up to 64 KiB), and this many statuses are kept. */
        const val MAX_PENDING = 50
        const val MAX_STATUSES = 20

        private const val CLOCK_SLACK_MS = 1_000L

        /** Failures nobody named (not a [BackendException]) a record may have before it is given up on. */
        const val MAX_UNEXPLAINED = 5
    }
}
