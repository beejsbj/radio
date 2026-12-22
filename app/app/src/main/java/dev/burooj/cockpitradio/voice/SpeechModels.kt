package dev.burooj.cockpitradio.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import audio.soniqo.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import java.io.File

/** How the phone is online now, as it matters for a big download. */
enum class ModelNetwork { Unmetered, Mobile, OtherMetered }

/** What a download needs from the phone: the platform's answers, replaced by a stand-in in tests. */
interface ModelPlatform {
    /** Bytes still to fetch (an estimate from published sizes); 0 when everything is here. */
    fun bytesToFetch(context: Context, engine: VoiceEngine): Long

    fun network(context: Context): ModelNetwork

    /** Whether a waiting download may start by itself: the active network is unmetered and Android has seen it work. */
    fun validatedUnmetered(context: Context): Boolean = network(context) == ModelNetwork.Unmetered

    /** The network as it changes while a download runs (the first value is how it is now). Tests drive it by hand. */
    fun networkChanges(context: Context): Flow<ModelNetwork> = emptyFlow()

    /** The models' directory once they are all here, downloading what is missing; [onPercent] reports progress. */
    suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String
}

/**
 * A running download was stopped because the phone left an unmetered network and Burooj hadn't
 * agreed to a metered one (T-258). What it fetched stays, and the next download resumes by Range.
 */
class DownloadNeedsConsent(val consent: SpeechModelStore.Consent) : Exception("the network became metered")

/**
 * The speech models a call needs (about 330 MB with Kokoro: Silero VAD, Parakeet-EOU, Kokoro; the
 * other [VoiceEngine] has its own set; each also takes Smart Turn v3.2, 11 MB, for hands-free
 * turns), shared by every call and downloaded at most once at a time for each engine.
 *
 * The download runs in the app's own scope, not a call's: ending the call doesn't stop it, so a
 * started download finishes while Radio's process lives, and if the process dies it resumes by
 * Range on the next call (app/speech/UPSTREAM.md). The call screen says so while it runs.
 */
class SpeechModelStore(scope: CoroutineScope, private val platform: ModelPlatform) {
    private val downloads = Downloads<VoiceEngine, String>(scope)

    // One progress flow for each engine, so two downloads never overwrite each other's bar.
    private val percents = VoiceEngine.entries.associateWith { MutableStateFlow(0) }

    // The engines whose running download Burooj agreed to on a metered network.
    private val consented = mutableSetOf<VoiceEngine>()

    /** [engine]'s running download's progress, by bytes. */
    fun percent(engine: VoiceEngine): StateFlow<Int> = percents.getValue(engine).asStateFlow()

    /**
     * Whether [engine]'s own models are downloading. Another engine's download doesn't count: the
     * metered-network consent a download needs is for the bytes of the engine being asked for.
     */
    fun downloading(engine: VoiceEngine): Boolean = downloads.isActive(engine)

    /** What a call must ask Burooj before it fetches or joins a download: about [bytes], [mobile] or another metered network. */
    data class Consent(val bytes: Long, val mobile: Boolean)

    /**
     * Whether a call must ask before downloading [engine]'s models, and what to ask. Nothing is
     * needed on an unmetered network, or when nothing is left to fetch. A download already running
     * is no consent either, unless Burooj agreed to it: one started on Wi-Fi and joined from
     * mobile data would otherwise fetch the rest over mobile data unasked.
     */
    @Synchronized
    fun consentNeeded(context: Context, engine: VoiceEngine): Consent? {
        val network = platform.network(context)
        if (network == ModelNetwork.Unmetered) return null
        if (downloading(engine) && engine in consented) return null
        val bytes = platform.bytesToFetch(context, engine)
        return if (bytes > 0) Consent(bytes, mobile = network == ModelNetwork.Mobile) else null
    }

    /** Wait for an unmetered network that works. A queued callback can describe an earlier network. */
    internal suspend fun awaitUnmetered(context: Context) {
        if (platform.validatedUnmetered(context)) return
        platform.networkChanges(context).firstOrNull {
            it == ModelNetwork.Unmetered && platform.validatedUnmetered(context)
        } ?: awaitCancellation()
    }

    /** Burooj agreed to [engine]'s download on a metered network: until it ends, joining it needs no second ask. */
    @Synchronized
    fun consentGiven(engine: VoiceEngine) {
        consented += engine
    }

    /**
     * The models' directory once they are all here: joins [engine]'s running download or starts one.
     * For Kokoro it also fetches the other English voices ([VoiceAssets]), a few KB each.
     */
    fun fetch(context: Context, engine: VoiceEngine): Deferred<String> =
        downloads.start(engine) {
            val percent = percents.getValue(engine)
            // A new download starts at 0, not where the last one failed.
            percent.value = 0
            try {
                val dir = fetchWatchingNetwork(context.applicationContext, engine) { percent.value = it.coerceIn(0, 100) }
                if (engine == VoiceEngine.Kokoro) VoiceAssets.ensureKokoroVoices(File(dir))
                dir
            } finally {
                synchronized(this@SpeechModelStore) { consented -= engine }
            }
        }

    /**
     * [ModelPlatform.ensure], stopped if the phone leaves an unmetered network while Burooj hasn't
     * agreed to a metered one (T-258): the stop is [DownloadNeedsConsent], the call asks again, and
     * the next fetch resumes by Range from what was kept. An agreed download carries on.
     */
    private suspend fun fetchWatchingNetwork(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String = coroutineScope {
        val watching = launch(start = CoroutineStart.UNDISPATCHED) {
            platform.networkChanges(context).collect { network ->
                checkDownloadNetwork(context, engine, network)
            }
        }
        try {
            // The active network can change while the start or resume is being dispatched.
            checkDownloadNetwork(context, engine, platform.network(context))
            ensureActive()
            platform.ensure(context, engine, onPercent)
        } finally {
            watching.cancel()
        }
    }

    private fun checkDownloadNetwork(context: Context, engine: VoiceEngine, network: ModelNetwork) {
        if (network == ModelNetwork.Unmetered) return
        if (synchronized(this) { engine in consented }) return
        val bytes = platform.bytesToFetch(context, engine)
        if (bytes > 0) throw DownloadNeedsConsent(Consent(bytes, mobile = network == ModelNetwork.Mobile))
    }
}

internal class DeviceModelPlatform : ModelPlatform {
    override fun bytesToFetch(context: Context, engine: VoiceEngine): Long =
        if (SpeechModels.ready(context, engine)) 0L
        else ModelManager.plannedModelBytes(context, ttsModel = engine.model, enableSmartTurn = SpeechModels.SMART_TURN, enableEnhancer = SpeechModels.ENHANCER)

    override fun network(context: Context): ModelNetwork {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val active = connectivity.activeNetwork ?: return ModelNetwork.OtherMetered
        return classify(connectivity.getNetworkCapabilities(active))
    }

    // Wi-Fi with a sign-in page is unmetered but not validated. One read of the active network answers both.
    // shortcut: an app VPN (Tailscale) is the active network and Android calls it validated without probing it, so
    // this can't see a sign-in page under one; upgrade by also checking the network under an active VPN.
    override fun validatedUnmetered(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        return classify(caps) == ModelNetwork.Unmetered &&
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    override fun networkChanges(context: Context): Flow<ModelNetwork> = callbackFlow {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            // The default network's capabilities, as the system reports them: the first call is how it is now.
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(classify(caps))
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }

    /**
     * Whether a progress report is a place to stop. Not the one after a file's last byte: the download reports
     * once more there, before the size check and rename, so stopping would leave a whole `.tmp` behind (and the
     * file has nothing left to fetch over the network anyway). A file of unknown length can't be told from its end.
     */
    internal fun stopCheckApplies(p: ModelManager.Progress): Boolean =
        p.fileTotalBytes <= 0 || p.bytesDownloaded < p.fileTotalBytes

    private fun classify(caps: NetworkCapabilities?): ModelNetwork = when {
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true -> ModelNetwork.Unmetered
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> ModelNetwork.Mobile
        else -> ModelNetwork.OtherMetered
    }

    // Stopping the download means stopping its job: the blocking read loop only looks at progress
    // reports (about every megabyte), so each one checks the job, and a cancelled one throws out of
    // the loop, leaving the partial file for the next Range request (T-258).
    override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String {
        val job = currentCoroutineContext().job
        return ModelManager.ensureModels(
            context, ttsModel = engine.model, enableSmartTurn = SpeechModels.SMART_TURN, enableEnhancer = SpeechModels.ENHANCER,
            onProgress = { p ->
                if (stopCheckApplies(p)) job.ensureActive()
                if (p.totalBytes > 0) onPercent((p.totalBytesDownloaded * 100 / p.totalBytes).toInt())
            },
        )
    }
}

/** The app's models, on the phone's own storage and network. */
object SpeechModels {
    /** Radio's model set: soniqo's defaults without the speech enhancer, with Smart Turn (11.1 MB,
     *  T-213). Push-to-talk calls don't use Smart Turn, but one set means one shared download. */
    internal const val ENHANCER = false
    internal const val SMART_TURN = true

    private val platform = DeviceModelPlatform()

    /** Every call's shared store. */
    val store = SpeechModelStore(CoroutineScope(SupervisorJob() + Dispatchers.IO), platform)

    /** How the phone is online now, for a download's metered-network ask (T-216's voice model too). */
    fun network(context: Context): ModelNetwork = platform.network(context)

    fun ready(context: Context, engine: VoiceEngine = VoiceEngine.Default): Boolean =
        ModelManager.areModelsReady(context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER)
}
