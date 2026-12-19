package dev.burooj.cockpitradio.calling

import android.content.Context
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.security.DeviceKeyVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File

/** One outbox shared by the call service and the activity. Open and enqueue off the UI thread. */
class FeedbackDelivery internal constructor(
    private val scope: CoroutineScope,
    private val rootDirectory: () -> File,
    private val pairingId: () -> String?,
    private val connect: (String) -> Backend,
    private val serial: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, scope: CoroutineScope) : this(
        scope,
        rootDirectory = { File(context.noBackupFilesDir, "feel") },
        pairingId = { DeviceKeyVault(context).pairingId() },
        connect = { id ->
            val vault = DeviceKeyVault(context)
            HermesBackend(BuildConfig.BACKEND_URL, deviceKey = {
                if (id != vault.pairingId()) null else vault.key()?.takeIf { id == vault.pairingId() }
            })
        },
    )

    private var pairing: String? = null
    private var backend: Backend? = null
    private var owner: CoroutineScope? = null
    private var outbox: FeedbackOutbox? = null
    private val _statuses = MutableStateFlow<List<FeedbackStatus>>(emptyList())
    val statuses = _statuses.asStateFlow()
    internal data class Words(val markId: String, val message: String)
    private val _words = MutableStateFlow<Words?>(null)
    internal val words = _words.asStateFlow()

    // Owned by serial. A locally refused record never enters the outbox, so retain only its
    // status here. Updating a receipt in place keeps it before any later marks and taps.
    private val ordered = linkedMapOf<String, FeedbackStatus>()
    private val localFailures = mutableMapOf<String, Long>()
    private var latestMark: String? = null

    private fun publish(failed: FeedbackStatus? = null) {
        val now = clock()
        val saved = outbox?.statuses?.value.orEmpty().associateBy { it.recordId }
        localFailures.entries.removeAll { (id, at) -> id in saved || now - at !in 0L until FeedbackOutbox.STATUS_KEEP_MS }
        ordered.keys.retainAll(saved.keys + localFailures.keys)
        ordered.putAll(saved)
        if (failed != null && failed.recordId !in ordered) {
            ordered[failed.recordId] = failed
            localFailures[failed.recordId] = now
        }
        var settled = 0
        val visible = ordered.values.toList().asReversed().filter {
            it.state == FeedbackState.Pending || ++settled <= FeedbackOutbox.MAX_STATUSES
        }.asReversed()
        val ids = visible.map { it.recordId }.toSet()
        localFailures.keys.retainAll(ids)
        if (ids.none { it == latestMark }) {
            latestMark = null
            _words.value = null
        }
        _statuses.value = visible
    }

    private fun open(): FeedbackOutbox? {
        val id = pairingId()
        if (id == pairing && outbox != null) return outbox
        owner?.cancel()
        outbox = null
        backend = null
        if (id != pairing) {
            ordered.clear()
            localFailures.clear()
            _statuses.value = emptyList()
            latestMark = null
            _words.value = null
        }
        pairing = id
        val root = rootDirectory()
        // Only this outbox's files. A fresh pairing cannot inherit or send a previous pairing's queue.
        root.listFiles()?.filter { it.isDirectory && it.name != id }?.forEach { it.deleteRecursively() }
        if (id == null) return null
        val backend = connect(id)
        this.backend = backend
        val session = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        owner = session
        val box = FeedbackOutbox(File(root, id), backend, session, clock = clock, io = serial)
        outbox = box
        session.launch(serial) {
            box.statuses.collect { if (outbox === box) publish() }
        }
        return box
    }

    fun resume() {
        scope.launch(serial) {
            runCatching { open()?.retryNow() }
            publish()
        }
    }

    // Never block the call engine or the main thread on file IO. Serialize submissions in
    // the process scope so the call ending cannot cancel or reorder the last marker and timing.
    fun send(record: FeedbackRecord, callPairing: String?) {
        if (record is FeedbackRecord.Marker) require(record.transcript.isEmpty())
        scope.launch(serial) {
            val result = try {
                val box = open()
                if (pairing != callPairing) return@launch
                box?.enqueue(record)
            } catch (_: Exception) { null }
            if (record is FeedbackRecord.Marker && result != Enqueued.AlreadyHere) {
                latestMark = record.recordId
                _words.value = null
            }
            val failed = if (record !is FeedbackRecord.Timings && (result == null || result == Enqueued.Refused)) {
                val kind = if (record is FeedbackRecord.Marker) FeedbackKind.Marker else FeedbackKind.Tap
                FeedbackStatus(record.recordId, kind, FeedbackState.Failed)
            } else null
            publish(failed)
        }
    }

    internal fun wordsStatus(id: String?, message: String) {
        scope.launch(serial) {
            if (id != null && id == latestMark && pairing == pairingId()) _words.value = Words(id, message)
        }
    }

    /** Resolve the original pairing again. Words never enter the outbox or follow a re-pair. */
    internal suspend fun attach(words: FeedbackRecord.Marker, callPairing: String?, connected: () -> Boolean): String {
        val intake = withContext(serial) {
            val box = runCatching { open() }.getOrNull()
            backend?.takeIf {
                pairing == callPairing && box?.statuses?.value?.any { it.recordId == words.recordId && it.state != FeedbackState.Failed } == true
            }
        } ?: return FeedbackWords.UNAVAILABLE
        if (!connected()) return FeedbackWords.UNAVAILABLE
        val id = words.recordId
        return FeedbackWords.attach(intake, words) {
            withContext(serial) {
                if (backend === intake && pairingId() == callPairing) outbox?.receivedMarker(id)
            }
            if (!connected()) throw BackendException.NotPermitted("The connection changed before attachment.")
        }
    }
}

internal fun feedbackSummary(statuses: List<FeedbackStatus>): String? {
    val last = statuses.lastOrNull() ?: return null
    val kind = if (last.kind == FeedbackKind.Tap) "Rating" else "Mark"
    val state = when (last.state) {
        FeedbackState.Pending -> "pending"
        FeedbackState.Received -> "received"
        FeedbackState.Failed -> "failed to confirm"
    }
    val older = statuses.dropLast(1)
    val pending = older.count { it.state == FeedbackState.Pending }
    val failed = older.count { it.state == FeedbackState.Failed }
    return buildString {
        append("$kind $state.")
        if (pending > 0) append(" $pending earlier pending.")
        if (failed > 0) append(" $failed earlier unconfirmed.")
    }
}
