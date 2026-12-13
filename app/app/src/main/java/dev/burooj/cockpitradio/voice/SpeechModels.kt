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

/**
 * The speech models a call needs (about 330 MB with Kokoro: Silero VAD, Parakeet-EOU, Kokoro; the
 * other [VoiceEngine] has its own set; each also takes Smart Turn v3.2, 11 MB, for hands-free
 * turns), shared by every call and downloaded at most once at a time for each engine.
 *
 * The download runs in the app's own scope, not a call's: ending the call doesn't stop it, so a
 * started download finishes while Radio's process lives, and if the process dies it resumes by
 * Range on the next call (app/speech/UPSTREAM.md). The call screen says so while it runs.
 */
object SpeechModels {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = Downloads<VoiceEngine, String>(scope)

    // One progress flow for each engine, so two downloads never overwrite each other's bar.
    private val percents = VoiceEngine.entries.associateWith { MutableStateFlow(0) }

    /** [engine]'s running download's progress, by bytes. */
    fun percent(engine: VoiceEngine): StateFlow<Int> = percents.getValue(engine).asStateFlow()

    /** Radio's model set: soniqo's defaults without the speech enhancer, with Smart Turn (11.1 MB,
     *  T-213). Push-to-talk calls don't use Smart Turn, but one set means one shared download. */
    private const val ENHANCER = false
    private const val SMART_TURN = true

    fun ready(context: Context, engine: VoiceEngine = VoiceEngine.Default): Boolean =
        ModelManager.areModelsReady(context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER)

    /** Bytes still to fetch (an estimate from published sizes); 0 when everything is here. */
    fun bytesToFetch(context: Context, engine: VoiceEngine = VoiceEngine.Default): Long =
        if (ready(context, engine)) 0L else ModelManager.plannedModelBytes(context, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER)

    /**
     * Whether [engine]'s own models are downloading. Another engine's download doesn't count: the
     * metered-network consent a download needs is for the bytes of the engine being asked for.
     */
    fun downloading(engine: VoiceEngine): Boolean = downloads.isActive(engine)

    /**
     * The models' directory once they are all here: joins [engine]'s running download or starts one.
     * For Kokoro it also fetches the other English voices ([VoiceAssets]), a few KB each.
     */
    fun fetch(context: Context, engine: VoiceEngine = VoiceEngine.Default): Deferred<String> =
        downloads.start(engine) {
            val percent = percents.getValue(engine)
            val dir = ModelManager.ensureModels(
                context.applicationContext, ttsModel = engine.model, enableSmartTurn = SMART_TURN, enableEnhancer = ENHANCER,
                onProgress = { p ->
                    if (p.totalBytes > 0) percent.value = (p.totalBytesDownloaded * 100 / p.totalBytes).toInt().coerceIn(0, 100)
                },
            )
            if (engine == VoiceEngine.Kokoro) VoiceAssets.ensureKokoroVoices(File(dir))
            dir
        }

    /** How the phone is online now, as it matters for a big download. */
    enum class Network { Unmetered, Mobile, OtherMetered }

    fun network(context: Context): Network {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        if (!connectivity.isActiveNetworkMetered) return Network.Unmetered
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) Network.Mobile else Network.OtherMetered
    }
}
