package dev.burooj.cockpitradio.calling

import android.content.Context
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.backend.Backend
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

/** One outbox shared by the call service and the activity. Open and enqueue off the UI thread. */
class FeedbackDelivery internal constructor(
    private val scope: CoroutineScope,
    private val rootDirectory: () -> File,
    private val pairingId: () -> String?,
    private val connect: (String) -> Backend,
    private val serial: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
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

    @Synchronized
    private fun open(): FeedbackOutbox? {
        val id = pairingId()
        if (id == pairing && outbox != null) return outbox
        owner?.cancel()
        outbox = null
        backend = null
        _statuses.value = emptyList()
        _words.value = null
        pairing = id
        val root = rootDirectory()
        // Only this outbox's files. A fresh pairing cannot inherit or send a previous pairing's queue.
        root.listFiles()?.filter { it.isDirectory && it.name != id }?.forEach { it.deleteRecursively() }
        if (id == null) return null
        val backend = connect(id)
        this.backend = backend
        val session = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        owner = session
        val box = FeedbackOutbox(File(root, id), backend, session, io = serial)
        outbox = box
        session.launch {
            box.statuses.collectLatest { list -> synchronized(this@FeedbackDelivery) {
                if (outbox === box) _statuses.value = list
            } }
        }
        return box
    }

    fun resume() {
        scope.launch(serial) { runCatching { open()?.retryNow() } }
    }

    // Never block the call engine or the main thread on file IO. Serialize submissions in
    // the process scope so the call ending cannot cancel or reorder the last marker and timing.
    fun send(record: FeedbackRecord, callPairing: String?) {
        if (record is FeedbackRecord.Marker) {
            require(record.transcript.isEmpty())
            _words.value = null
        }
        scope.launch(serial) {
            val result = try {
                open()?.takeIf { pairing == callPairing }?.enqueue(record)
            } catch (_: Exception) { null }
            if (record !is FeedbackRecord.Timings && (result == null || result == Enqueued.Refused)) {
                val kind = if (record is FeedbackRecord.Marker) FeedbackKind.Marker else FeedbackKind.Tap
                _statuses.value = _statuses.value.takeLast(19) + FeedbackStatus(record.recordId, kind, FeedbackState.Failed)
            }
        }
    }

    internal fun wordsStatus(id: String?, message: String) {
        _words.value = id?.let { Words(it, message) }
    }

    /** Resolve the original pairing again. Words never enter the outbox or follow a re-pair. */
    internal suspend fun attach(words: FeedbackRecord.Marker, callPairing: String?): String {
        val intake = withContext(serial) {
            val box = runCatching { open() }.getOrNull()
            backend?.takeIf {
                pairing == callPairing && box?.statuses?.value?.any { it.recordId == words.recordId && it.state != FeedbackState.Failed } == true
            }
        } ?: return FeedbackWords.UNAVAILABLE
        val id = words.recordId
        return FeedbackWords.attach(intake, words) {
            withContext(serial) {
                if (backend === intake && pairingId() == callPairing) outbox?.receivedMarker(id)
            }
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
