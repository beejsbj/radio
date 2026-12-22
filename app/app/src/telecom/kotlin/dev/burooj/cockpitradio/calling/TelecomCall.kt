package dev.burooj.cockpitradio.calling

import android.content.Context
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallException
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Each line says which path a call took. None may name the bot or carry an exception's own message. */
private const val TAG = "RadioTelecom"

private var platform: AndroidTelecom? = null

/** Called on main. Jetpack unregisters the prior account on registration, so share one manager. */
internal fun platformTelecom(context: Context): CallRegistrar? {
    if (Build.VERSION.SDK_INT < 34) {
        Log.i(TAG, "telecom: not tried (SDK ${Build.VERSION.SDK_INT}); using ordinary call audio")
        return null
    }
    return platform ?: AndroidTelecom(context).also { platform = it }
}

internal fun interface TelecomRegistrar : CallRegistrar {
    override fun prepare(owner: CallRegistration.Owner) = TelecomCall(owner, this)

    /** Suspends for the lifetime of the call. [TelecomCall.added] signals admission. */
    suspend fun addCall(name: String, call: TelecomCall)
}

/** [CallsManager.addCall], so a test can play Android's side of it. */
internal typealias AddCall = suspend (
    attributes: CallAttributesCompat,
    onAnswer: suspend (Int) -> Unit,
    onDisconnect: suspend (DisconnectCause) -> Unit,
    onSetActive: suspend () -> Unit,
    onSetInactive: suspend () -> Unit,
    block: CallControlScope.() -> Unit,
) -> Unit

private fun jetpackAddCall(context: Context): AddCall {
    val manager = CallsManager(context).apply { registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
    return { attributes, onAnswer, onDisconnect, onSetActive, onSetInactive, block ->
        manager.addCall(
            callAttributes = attributes, onAnswer = onAnswer, onDisconnect = onDisconnect,
            onSetActive = onSetActive, onSetInactive = onSetInactive, block = block,
        )
    }
}

internal class AndroidTelecom(
    context: Context,
    private val connect: (Context) -> AddCall = ::jetpackAddCall,
) : TelecomRegistrar {
    private val app = context.applicationContext

    // Never race an earlier addCall still waiting for a late handle or disconnect.
    private val lifetime = Mutex()
    private val jetpack by lazy { connect(app) }

    override suspend fun addCall(name: String, call: TelecomCall) = lifetime.withLock {
        val register = jetpack
        if (call.closed) return@withLock
        register(
            CallAttributesCompat(
                displayName = name.ifBlank { "Radio" },
                address = Uri.parse("radio:call"),
                direction = CallAttributesCompat.DIRECTION_OUTGOING,
                callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE,
                // Older releases lack SDK_INT_FULL and the per-call exclusion flag.
                isLogExcluded = if (Build.VERSION.SDK_INT >= 36 &&
                    Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
                ) true else null,
            ),
            /* onAnswer */ { error("Radio only starts outgoing calls") },
            /* onDisconnect */ { call.disconnected() },
            /* onSetActive */ { call.inactive(false) },
            /* onSetInactive */ { call.inactive(true) },
        ) { call.added(this) }
    }
}

/**
 * One accepted start. Only main changes ownership. The addCall job must survive service destruction
 * until Jetpack returns its handle (or refuses it), otherwise a late call can be left in Telecom.
 * Retiring the owner drops the service reference and makes every queued callback inert.
 */
internal class TelecomCall(
    owner: CallRegistration.Owner,
    private val registrar: TelecomRegistrar,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : CallRegistration {
    private val scope = CoroutineScope(SupervisorJob() + main)
    private var owner: CallRegistration.Owner? = owner
    private val live get() = owner?.takeIf { it.current() }
    @Volatile var closed = false
        private set
    private var control: CallControlScope? = null
    private var releasing = false
    private var leaving = false
    private var activation: Job? = null
    private var routes: Job? = null
    private val held = MutableStateFlow(false)
    private val ready = CompletableDeferred<Unit>()

    override fun start(name: String) {
        scope.launch(io) {
            var refused = false
            var why = "Telecom removed it"
            try {
                registrar.addCall(name, this@TelecomCall)
            } catch (e: Exception) {
                // A timed out admission can still acquire its route. Only a refused start may
                // switch to local audio. An exception after admission ends this call.
                refused = e !is CancellationException &&
                    !(e is CallException && e.code == CallException.ERROR_OPERATION_TIMED_OUT)
                why = describe(e)
            } finally {
                withContext(main) {
                    // A remote hang-up already detached its owner. Never resurrect it as a fallback.
                    if (!closed && !releasing) {
                        val local = refused && control == null
                        Log.i(TAG, "telecom: " + when {
                            local -> "refused ($why); using ordinary call audio"
                            control == null -> "not admitted ($why); ending the call"
                            else -> "failed after admission ($why); ending the call"
                        })
                        if (local) fallback() else terminate()
                    }
                }
            }
        }
    }

    override suspend fun awaitAudio() {
        // Jetpack bounds addCall to 5s, activation to another 3s here. Also bound a wedged
        // account registration. Abort on unresolved ownership instead of opening both routes.
        if (withTimeoutOrNull(10_000) { ready.await() } == null) {
            Log.i(TAG, "telecom: setup timed out; ending the call")
            error("Telecom setup timed out")
        }
    }

    override fun release() {
        if (closed || leaving) return
        leaving = true
        activation?.cancel()
        routes?.cancel()
        control?.let { disconnect(it, retryLocally = true) }
    }

    /** Jetpack invokes the non-suspending block on its own dispatcher. */
    fun added(handle: CallControlScope) {
        scope.launch {
            control = handle
            val target = live
            if (target == null) {
                detach()
                disconnect(handle)
                return@launch
            }
            Log.i(TAG, "telecom: admitted")
            if (leaving) {
                disconnect(handle, retryLocally = true)
                return@launch
            }
            target.repost()
            activation = scope.launch activate@{
                // The outgoing call is initially DIALING. Never take it back from a system hold.
                val refusal = if (held.value) null else request { handle.setActive() }
                if (live == null) return@activate
                if (refusal != null && !held.value) {
                    Log.i(TAG, "telecom: activation failed ($refusal)")
                    // Do not touch AudioManager until Telecom has released the call.
                    disconnect(handle, retryLocally = true)
                    return@activate
                }
                Log.i(TAG, if (held.value) "telecom: on hold before it was active" else "telecom: active")
                routes = watchRoutes(handle)
                ready.complete(Unit)
            }
        }
    }

    // Jetpack has a five-second deadline. Await only the service transition, never voice lookup,
    // activation, a route request, or runtime shutdown. Cancel a queued command on timeout.
    private suspend fun command(action: (CallRegistration.Owner) -> Unit) {
        if (closed) return
        val task = scope.async { live?.let(action) }
        try {
            withTimeout(COMMAND_MS) { task.await() }
        } finally {
            task.cancel()
        }
    }

    suspend fun inactive(value: Boolean) = command { target ->
        // Once Radio leaves, only the ordinary path decides what holds the call.
        if (!leaving && held.value != value) {
            held.value = value
            target.hold(value)
        }
    }

    suspend fun disconnected() = command {
        // Even a not-yet-delivered control belongs to this system disconnect.
        releasing = true
        terminate()
    }

    private fun terminate() {
        val target = live
        detach()
        target?.end()
    }

    private fun fallback() {
        val target = live
        detach()
        target?.fallback()
        ready.complete(Unit)
    }

    private fun detach() {
        closed = true
        owner = null
        routes?.cancel()
        activation?.cancel()
    }

    override fun close() {
        if (closed) return
        detach()
        control?.let { disconnect(it) }
    }

    private fun disconnect(handle: CallControlScope, retryLocally: Boolean = false) {
        if (releasing) return
        releasing = true
        scope.launch {
            val refusal = request { handle.disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
            if (retryLocally && !closed) {
                Log.i(TAG, "telecom: " + if (refusal == null) "released; using ordinary call audio" else "release failed ($refusal); ending the call")
                if (refusal == null) fallback() else terminate()
            }
            if (refusal != null) scope.cancel()
        }
    }

    /** Null once Telecom has done it, else why it didn't, for the log. */
    private suspend fun request(block: suspend () -> CallControlResult): String? = try {
        when (val result = withTimeoutOrNull(COMMAND_MS) { withContext(io) { block() } }) {
            is CallControlResult.Success -> null
            is CallControlResult.Error -> "error code ${result.errorCode}"
            null -> "timed out"
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        describe(e)
    }

    private fun describe(e: Exception): String = when {
        e !is CallException -> e.javaClass.simpleName
        e.code == CallException.ERROR_OPERATION_TIMED_OUT -> "timed out"
        else -> "CallException code ${e.code}"
    }

    private fun watchRoutes(handle: CallControlScope) = scope.launch {
        var current: CallEndpointCompat? = null
        launch { handle.currentCallEndpoint.collect { current = it } }
        // React to availability and resume. A manual change of the current route alone stays put.
        combine(handle.availableEndpoints, held) { outputs, paused ->
            if (paused) null else PREFERENCE.firstNotNullOfOrNull { type ->
                outputs.firstOrNull { it.type == type && it == current } ?: outputs.firstOrNull { it.type == type }
            }
        }.distinctUntilChanged().collectLatest { endpoint ->
            if (endpoint == null || current == endpoint || live == null || held.value) return@collectLatest
            request { handle.requestEndpointChange(endpoint) }?.let { Log.w(TAG, "telecom: route type ${endpoint.type} refused ($it)") }
        }
    }

    private companion object {
        const val COMMAND_MS = 3_000L
        val PREFERENCE = listOf(
            CallEndpointCompat.TYPE_BLUETOOTH, CallEndpointCompat.TYPE_WIRED_HEADSET, CallEndpointCompat.TYPE_SPEAKER,
        )
    }
}
