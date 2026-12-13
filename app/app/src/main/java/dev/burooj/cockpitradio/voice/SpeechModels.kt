package dev.burooj.cockpitradio.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import audio.soniqo.speech.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The speech models a call needs (about 330 MB: Silero VAD, Parakeet-EOU, Kokoro), shared by every
 * call and downloaded at most once at a time.
 *
 * The download runs in the app's own scope, not a call's: ending the call doesn't stop it, so a
 * started download finishes while Radio's process lives, and if the process dies it resumes by
 * Range on the next call (app/speech/UPSTREAM.md). The call screen says so while it runs.
 */
object SpeechModels {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Deferred<String>? = null

    private val _percent = MutableStateFlow(0)
    /** The running download's progress, by bytes. */
    val percent: StateFlow<Int> = _percent.asStateFlow()

    /** Radio's model set: soniqo's defaults without the speech enhancer. */
    private const val ENHANCER = false

    fun ready(context: Context): Boolean = ModelManager.areModelsReady(context, enableEnhancer = ENHANCER)

    /** Bytes still to fetch (an estimate from published sizes); 0 when everything is here. */
    fun bytesToFetch(context: Context): Long =
        if (ready(context)) 0L else ModelManager.plannedModelBytes(context, enableEnhancer = ENHANCER)

    @get:Synchronized
    val downloading: Boolean get() = running?.isActive == true

    /** The models' directory once they are all here: joins the running download or starts one. */
    @Synchronized
    fun fetch(context: Context): Deferred<String> =
        running?.takeIf { it.isActive } ?: scope.async {
            ModelManager.ensureModels(context.applicationContext, enableEnhancer = ENHANCER, onProgress = { p ->
                if (p.totalBytes > 0) _percent.value = (p.totalBytesDownloaded * 100 / p.totalBytes).toInt().coerceIn(0, 100)
            })
        }.also { running = it }

    /** How the phone is online now, as it matters for a big download. */
    enum class Network { Unmetered, Mobile, OtherMetered }

    fun network(context: Context): Network {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        if (!connectivity.isActiveNetworkMetered) return Network.Unmetered
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) Network.Mobile else Network.OtherMetered
    }
}
