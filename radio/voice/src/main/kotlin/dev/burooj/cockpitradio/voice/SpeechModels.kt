package dev.burooj.cockpitradio.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.TtsModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** How the phone is online now, as it matters for a large model download. */
enum class ModelNetwork { Unmetered, Mobile, OtherMetered }

/** What a host or debug screen can show for speech model readiness. */
sealed interface SpeechModelState {
    data object NotDownloaded : SpeechModelState

    data class NeedsConsent(
        val bytes: Long,
        val mobile: Boolean,
    ) : SpeechModelState

    data class Downloading(
        val percent: Int,
    ) : SpeechModelState

    data class Ready(
        val modelDir: String,
    ) : SpeechModelState

    data class Failed(
        val message: String,
    ) : SpeechModelState
}

/** In-flight download deduplication: asking for a download already running joins it. */
class Downloads<K, V>(
    private val scope: CoroutineScope,
) {
    private val running = mutableMapOf<K, Deferred<V>>()

    @Synchronized
    fun isActive(key: K): Boolean = running[key]?.isActive == true

    @Synchronized
    fun start(
        key: K,
        block: suspend () -> V,
    ): Deferred<V> = running[key]?.takeIf { it.isActive } ?: scope.async { block() }.also { running[key] = it }
}

/** Platform answers for model downloads; replaced by a fake in unit tests. */
interface ModelPlatform {
    fun isReady(context: Context): Boolean

    fun modelDir(context: Context): String

    fun bytesToFetch(context: Context): Long

    fun network(context: Context): ModelNetwork

    fun validatedUnmetered(context: Context): Boolean = network(context) == ModelNetwork.Unmetered

    fun networkChanges(context: Context): Flow<ModelNetwork> = emptyFlow()

    suspend fun ensure(
        context: Context,
        onPercent: (Int) -> Unit,
    ): String
}

/**
 * Thrown inside the download progress callback when the phone switches to a metered network without
 * consent. Partial `.tmp` files stay on disk so the next attempt resumes by HTTP Range.
 */
class DownloadNeedsConsent(
    val bytes: Long,
    val mobile: Boolean,
) : Exception("the network became metered")

/**
 * Manages the on-device speech model set (Silero VAD + Parakeet-EOU 120M INT8 + Smart Turn v3.2 +
 * Kokoro 82M short-turn graph, which soniqo's native `SpeechPipeline` loads even in
 * `TRANSCRIBE_ONLY` mode — ~500 MB total).
 *
 * - Asks before downloading over mobile data or another metered network.
 * - Resumes interrupted downloads via HTTP Range.
 * - Android may mark a VPN (e.g. Tailscale) as validated even when Wi-Fi underneath is broken, so
 *   a failed download always leaves the store in a retryable state.
 */
class SpeechModelStore(
    scope: CoroutineScope,
    private val platform: ModelPlatform,
) {
    private val downloads = Downloads<Unit, String>(scope)
    private val _percent = MutableStateFlow(0)
    val percent: StateFlow<Int> = _percent.asStateFlow()

    private val _state = MutableStateFlow<SpeechModelState>(SpeechModelState.NotDownloaded)
    val state: StateFlow<SpeechModelState> = _state.asStateFlow()

    @Volatile
    private var consented = false

    fun isReady(context: Context): Boolean = platform.isReady(context)

    fun modelDirOrNull(context: Context): String? = if (platform.isReady(context)) platform.modelDir(context) else null

    fun downloading(): Boolean = downloads.isActive(Unit)

    data class Consent(
        val bytes: Long,
        val mobile: Boolean,
    )

    @Synchronized
    fun consentNeeded(context: Context): Consent? {
        if (platform.isReady(context)) return null
        val network = platform.network(context)
        if (network == ModelNetwork.Unmetered) return null
        if (downloading() && consented) return null
        val bytes = platform.bytesToFetch(context)
        return if (bytes > 0) Consent(bytes, mobile = network == ModelNetwork.Mobile) else null
    }

    @Synchronized
    fun consentGiven() {
        consented = true
    }

    /**
     * Fetches the model set (joining any download already running). Set [allowMetered] when the
     * user has explicitly approved downloading over mobile/metered data.
     */
    fun fetch(
        context: Context,
        allowMetered: Boolean = false,
    ): Deferred<String> {
        if (allowMetered) consentGiven()
        return downloads.start(Unit) {
            _percent.value = 0
            _state.value = SpeechModelState.Downloading(0)
            try {
                val dir =
                    fetchWatchingNetwork(context.applicationContext ?: context) { p ->
                        val clamped = p.coerceIn(0, 100)
                        _percent.value = clamped
                        _state.value = SpeechModelState.Downloading(clamped)
                    }
                _percent.value = 100
                _state.value = SpeechModelState.Ready(dir)
                dir
            } catch (e: DownloadNeedsConsent) {
                _state.value = SpeechModelState.NeedsConsent(e.bytes, e.mobile)
                throw e
            } catch (e: Throwable) {
                _state.value = SpeechModelState.Failed(e.message ?: e.javaClass.simpleName)
                throw e
            } finally {
                synchronized(this@SpeechModelStore) { consented = false }
            }
        }
    }

    private suspend fun fetchWatchingNetwork(
        context: Context,
        onPercent: (Int) -> Unit,
    ): String =
        coroutineScope {
            val watching =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    platform.networkChanges(context).collect { network ->
                        checkDownloadNetwork(context, network)
                    }
                }
            try {
                checkDownloadNetwork(context, platform.network(context))
                ensureActive()
                platform.ensure(context, onPercent)
            } finally {
                watching.cancel()
            }
        }

    private fun checkDownloadNetwork(
        context: Context,
        network: ModelNetwork,
    ) {
        if (network == ModelNetwork.Unmetered) return
        if (synchronized(this) { consented }) return
        val bytes = platform.bytesToFetch(context)
        if (bytes > 0) throw DownloadNeedsConsent(bytes, mobile = network == ModelNetwork.Mobile)
    }
}

internal class DeviceModelPlatform : ModelPlatform {
    override fun isReady(context: Context): Boolean =
        ModelManager.areModelsReady(
            context,
            ttsModel = TTS_MODEL,
            enableSmartTurn = SMART_TURN,
            enableEnhancer = ENHANCER,
        )

    override fun modelDir(context: Context): String =
        ModelManager.modelDir(
            context,
            ttsModel = TTS_MODEL,
        )

    override fun bytesToFetch(context: Context): Long =
        if (isReady(context)) {
            0L
        } else {
            ModelManager.plannedModelBytes(
                context,
                ttsModel = TTS_MODEL,
                enableSmartTurn = SMART_TURN,
                enableEnhancer = ENHANCER,
            )
        }

    override fun network(context: Context): ModelNetwork {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val active = connectivity.activeNetwork ?: return ModelNetwork.OtherMetered
        return classify(connectivity.getNetworkCapabilities(active))
    }

    override fun validatedUnmetered(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        return classify(caps) == ModelNetwork.Unmetered &&
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    override fun networkChanges(context: Context): Flow<ModelNetwork> =
        callbackFlow {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) {
                        trySend(classify(caps))
                    }
                }
            connectivity.registerDefaultNetworkCallback(callback)
            awaitClose { connectivity.unregisterNetworkCallback(callback) }
        }

    internal fun stopCheckApplies(p: ModelManager.Progress): Boolean =
        p.fileTotalBytes <= 0 || p.bytesDownloaded < p.fileTotalBytes

    private fun classify(caps: NetworkCapabilities?): ModelNetwork =
        when {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true -> ModelNetwork.Unmetered
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> ModelNetwork.Mobile
            else -> ModelNetwork.OtherMetered
        }

    override suspend fun ensure(
        context: Context,
        onPercent: (Int) -> Unit,
    ): String {
        val job = currentCoroutineContext().job
        return ModelManager.ensureModels(
            context,
            ttsModel = TTS_MODEL,
            enableSmartTurn = SMART_TURN,
            enableEnhancer = ENHANCER,
            onProgress = { p ->
                if (stopCheckApplies(p)) job.ensureActive()
                if (p.totalBytes > 0) onPercent((p.totalBytesDownloaded * 100 / p.totalBytes).toInt())
            },
        )
    }

    companion object {
        // nativeCreate() loads TTS even in TRANSCRIBE_ONLY mode; keep Kokoro short-turn as the smallest ONNX set.
        val TTS_MODEL = TtsModel.KOKORO_SHORT_TURN
        const val SMART_TURN = true
        const val ENHANCER = false
    }
}

/** Shared default [SpeechModelStore] for hosts that do not inject one via Hilt. */
object SpeechModels {
    val store by lazy {
        SpeechModelStore(CoroutineScope(SupervisorJob() + Dispatchers.IO), DeviceModelPlatform())
    }
}
