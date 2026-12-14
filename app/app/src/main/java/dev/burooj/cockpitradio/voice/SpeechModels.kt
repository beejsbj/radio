package dev.burooj.cockpitradio.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import audio.soniqo.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** How the phone is online now, as it matters for a big download. */
enum class ModelNetwork { Unmetered, Mobile, OtherMetered }

/** What a download needs from the phone: the platform's answers, replaced by a stand-in in tests. */
interface ModelPlatform {
    /** Bytes still to fetch (an estimate from published sizes); 0 when everything is here. */
    fun bytesToFetch(context: Context, engine: VoiceEngine): Long

    fun network(context: Context): ModelNetwork

    /** The models' directory once they are all here, downloading what is missing; [onPercent] reports progress. */
    suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String
}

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
                val dir = platform.ensure(context.applicationContext, engine) { percent.value = it.coerceIn(0, 100) }
                if (engine == VoiceEngine.Kokoro) VoiceAssets.ensureKokoroVoices(File(dir))
                dir
            } finally {
                synchronized(this@SpeechModelStore) { consented -= engine }
            }
        }
}

/** The app's models, on the phone's own storage and network. */
object SpeechModels {
    /** Radio's model set: soniqo's defaults without the speech enhancer, with Smart Turn (11.1 MB,
     *  T-213). Push-to-talk calls don't use Smart Turn, but one set means one shared download. */
    private const val ENHANCER = false
    private const val SMART_TURN = true

    private val platform = object : ModelPlatform {
        override fun bytesToFetch(context: Context, engine: VoiceEngine): Long =
            if (ready(context, engine)) 0L
            else ModelManager.plannedModelBytes(context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER)

        override fun network(context: Context): ModelNetwork {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            if (!connectivity.isActiveNetworkMetered) return ModelNetwork.Unmetered
            val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) ModelNetwork.Mobile else ModelNetwork.OtherMetered
        }

        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String =
            ModelManager.ensureModels(
                context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER,
                onProgress = { p -> if (p.totalBytes > 0) onPercent((p.totalBytesDownloaded * 100 / p.totalBytes).toInt()) },
            )
    }

    /** Every call's shared store. */
    val store = SpeechModelStore(CoroutineScope(SupervisorJob() + Dispatchers.IO), platform)

    /** How the phone is online now, for a download's metered-network ask (T-216's voice model too). */
    fun network(context: Context): ModelNetwork = platform.network(context)

    fun ready(context: Context, engine: VoiceEngine = VoiceEngine.Default): Boolean =
        ModelManager.areModelsReady(context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER)
}
