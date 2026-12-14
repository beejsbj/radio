package dev.burooj.cockpitradio.calling

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.voice.FileInput
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.File

/**
 * Keeps a call alive while the screen is off and the phone is locked (spec: System integration).
 *
 * A foreground service of type microphone and media playback, with a silent notification that
 * says who the call is with and offers End call. It owns the one [CallRuntime] there is; the call
 * screen reads it from [Calls].
 *
 * Start a call from a shell (how the phone proofs do it):
 * `adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService
 *  -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto`
 *
 * Every way in goes through here (T-220): the call button, a wake phrase, the side key (Radio as the
 * default assistant), the quick-settings tile and the lock-screen button. [EXTRA_SOURCE] says which, for
 * the log only. From the moment a start is accepted until the call ends, [Calls.active] is true, so the
 * in-app updater holds its install for a call that is still looking up its bot's voice too.
 *
 * A call runs with the Feel settings (T-214): hands-free or push-to-talk, how turns end, and the
 * voice engine. From a shell, `--ez hands_free` and `--es engine` override them for one call. Debug builds
 * also take `--es proof_audio DIR`: play the WAV files in the app's `files/DIR` into the call in
 * place of the microphone, never sending a turn to the bot (T-213's latency proof); with
 * `--ez proof_feedback true` such a call still sends its Feel feedback (T-214's marker proof).
 */
class CallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var starting = false
    private var startJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = Calls.current.value
        val feel = FeelStore.get(this).current
        if (intent?.action == ACTION_START) Log.i(TAG, "call requested from ${intent.getStringExtra(EXTRA_SOURCE) ?: "the app"}")
        // Started with startForegroundService, so it goes foreground first in every case, then
        // stops at once when there is no call for the intent to act on.
        when (intent?.action) {
            ACTION_START -> start(
                intent.getStringExtra(EXTRA_BOT) ?: DEFAULT_BOT,
                intent.getStringExtra(EXTRA_NAME),
                VoiceEngine.fromId(intent.getStringExtra(EXTRA_ENGINE)) ?: feel.voiceEngine,
                intent.getStringExtra(EXTRA_VOICE),
                handsFree = intent.getBooleanExtra(EXTRA_HANDS_FREE, feel.handsFree),
                proofAudio = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_PROOF_AUDIO) else null,
                proofFeedback = BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_PROOF_FEEDBACK, false),
            )
            ACTION_TALK -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                call?.talk() ?: stopNow()
            }
            ACTION_END -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                call?.end() ?: stopNow()
            }
            else -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                if (call == null) stopNow()
            }
        }
        return START_NOT_STICKY
    }

    /** Stopped from outside (by the system, or the app's process going down): end the call too. */
    override fun onDestroy() {
        scope.cancel()
        Calls.current.value?.end()
        Calls.startAbandoned()
        super.onDestroy()
    }

    private fun stopNow() {
        // An End that comes while the call is still looking up its bot's voice stops that start too,
        // so no call begins in a service that is already stopping.
        startJob?.cancel()
        starting = false
        Calls.startAbandoned()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * [voice] is the bot's voice for [engine], when the app already holds the bot list (the call
     * button does), so the call starts at once. Without it (an adb or proof start) the bot list is
     * asked for it first, for at most [VOICE_LOOKUP_TIMEOUT_MS].
     */
    private fun start(botId: String, name: String?, engine: VoiceEngine, voice: String?, handsFree: Boolean, proofAudio: String?,
                      proofFeedback: Boolean = false) {
        // A second start mid-call (or while the first is still looking up the bot's voice) keeps
        // the running call's notification.
        Calls.current.value?.let { running ->
            goForeground(running.state.value.botName)
            return
        }
        val botName = name ?: botId.replaceFirstChar { it.uppercase() }
        goForeground(botName)
        if (starting) return
        starting = true
        Calls.startAccepted()
        val vault = DeviceKeyVault(applicationContext)
        // Debug proofs only: files in the app's own private files, never anything else.
        val proofFiles = proofAudio?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }?.let { dir ->
            File(filesDir, dir).listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name }.orEmpty()
        }
        val proof = Proof(handsFree = handsFree || proofFiles != null, files = proofFiles, feedback = proofFeedback)
        val backend = HermesBackend(BuildConfig.BACKEND_URL, deviceKey = vault::key)
        if (voice != null) {
            begin(backend, botId, botName, voice, engine, proof)
            return
        }
        startJob = scope.launch {
            begin(backend, botId, botName, withContext(Dispatchers.IO) { lookupVoice(backend, botId, engine) }, engine, proof)
        }
    }

    /** How a call starts: hands-free or not, and, for T-213's debug proof, the audio to play. */
    private class Proof(val handsFree: Boolean, val files: List<File>?, val feedback: Boolean = false)

    private fun begin(backend: HermesBackend, botId: String, botName: String, voice: String, engine: VoiceEngine, proof: Proof) {
        val proofFiles = proof.files
        // A file input has no microphone to keep the CPU awake while the screen is off.
        val proofWake = proofFiles?.let {
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cockpitradio:turn-proof")
                .apply { acquire(30 * 60 * 1000L) }
        }
        lateinit var runtime: CallRuntime
        runtime = CallRuntime(
            applicationContext,
            backend,
            CallBot(botId, botName, voice),
            onEnded = {
                proofWake?.takeIf { it.isHeld }?.release()
                Calls.ended(runtime.endedCall)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            },
            engine,
            settings = FeelStore.get(this).current.callSettings().copy(handsFree = proof.handsFree),
            input = proofFiles?.let { files -> { clock, endCall -> FileInput(files, clock, onDone = endCall) } },
            dryRun = proofFiles != null,
            feedbackInDryRun = proof.feedback,
        )
        Calls.started(runtime)
        starting = false
        runtime.start()
    }

    /**
     * Foreground as microphone and media playback when Android allows the microphone (Radio is in
     * front and has RECORD_AUDIO), else media playback alone, which still keeps the call and its
     * spoken replies alive. A later press of Talk, made in front, upgrades it.
     */
    private fun goForeground(botName: String) {
        val notification = notification(botName)
        val canRecord = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val both = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        try {
            startForeground(NOTIFICATION_ID, notification, if (canRecord) both else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: SecurityException) {
            Log.i(TAG, "microphone not allowed from here; media playback only (${e.message})")
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: IllegalStateException) {
            Log.i(TAG, "microphone not allowed from here; media playback only (${e.message})")
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
    }

    private fun notification(botName: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            // Silent: no sound, no vibration. The call itself is the only thing that speaks.
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Calls", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                    description = "Shown while a call is open."
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val end = PendingIntent.getService(
            this, 1, Intent(this, CallService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle("Call with $botName")
            .setContentText("Direct mode")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open)
            .addAction(0, "End call", end)
            .build()
    }

    companion object {
        const val ACTION_START = "dev.burooj.cockpitradio.action.START_CALL"
        const val ACTION_TALK = "dev.burooj.cockpitradio.action.TALK"
        const val ACTION_END = "dev.burooj.cockpitradio.action.END_CALL"
        const val EXTRA_BOT = "bot"
        const val EXTRA_NAME = "name"
        const val EXTRA_HANDS_FREE = "hands_free"
        const val EXTRA_PROOF_AUDIO = "proof_audio"

        /** Which way in started the call (T-220): a [Source] id. For the log; it changes nothing. */
        const val EXTRA_SOURCE = "source"

        /** The bot a call opens with when the way in names none (the tile, the side key): Otto, the default bot. */
        const val DEFAULT_BOT = "otto"

        /** Debug proofs: `--ez proof_feedback true` sends a proof call's Feel feedback to the intake (T-214). */
        const val EXTRA_PROOF_FEEDBACK = "proof_feedback"

        /** Debug and proofs: `--es engine kokoro|supertonic` speaks this call with that engine. */
        const val EXTRA_ENGINE = "engine"

        /**
         * The bot's voice for the engine the call speaks with, as the bot list gave it (empty for the
         * engine's default). Absent: the service asks the backend for the bot list itself.
         */
        const val EXTRA_VOICE = "voice"
        private const val CHANNEL = "calls"
        private const val NOTIFICATION_ID = 21
        private const val TAG = "RadioCallService"

        /** The intent that starts a call; [voice] null leaves the voice for the service to look up. */
        internal fun startIntent(
            context: Context, botId: String, botName: String, voice: String?, engine: VoiceEngine? = null, source: Source? = null,
        ): Intent =
            Intent(context, CallService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_BOT, botId).putExtra(EXTRA_NAME, botName)
                .apply { if (source != null) putExtra(EXTRA_SOURCE, source.id) }
                .apply { if (voice != null) putExtra(EXTRA_VOICE, voice) }
                // The voice was looked up for this engine: the call must speak with the same one.
                .apply { if (engine != null) putExtra(EXTRA_ENGINE, engine.id) }

        fun start(context: Context, botId: String, botName: String, voice: String? = null, engine: VoiceEngine? = null, source: Source? = null) =
            send(context, startIntent(context, botId, botName, voice, engine, source))

        fun talk(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_TALK))

        fun end(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_END))

        private fun send(context: Context, intent: Intent) = ContextCompat.startForegroundService(context, intent)
    }
}

/** The ways a call starts (T-220), as the log names them. */
enum class Source(val id: String) {
    Button("call button"),
    WakePhrase("a wake phrase"),
    Assistant("the assistant key"),
    Tile("the tile"),
    Notification("the notification button"),
}

/** The call that is running, if any, and the last one to end, until Burooj says how it felt (T-214). */
object Calls {
    private val _current = MutableStateFlow<CallRuntime?>(null)
    val current: StateFlow<CallRuntime?> = _current.asStateFlow()

    // A start the service has accepted, until its call is up (or the start is given up on).
    private val _starting = MutableStateFlow(false)

    /**
     * Whether a call is running or being started. A call starts by looking up its bot's voice, which can
     * take seconds, and the in-app updater must hold its install for those seconds too: installing replaces
     * the process, and a call started by a wake phrase, the side key or the tile is in it already.
     */
    val active: Flow<Boolean> = combine(_current, _starting) { call, starting -> call != null || starting }.distinctUntilChanged()

    internal fun startAccepted() {
        _starting.value = true
    }

    internal fun startAbandoned() {
        _starting.value = false
    }

    private val _lastEnded = MutableStateFlow<EndedCall?>(null)
    val lastEnded: StateFlow<EndedCall?> = _lastEnded.asStateFlow()

    internal fun started(runtime: CallRuntime) {
        _lastEnded.value = null
        _current.value = runtime
        _starting.value = false
    }

    internal fun ended(call: EndedCall? = null) {
        _lastEnded.value = call
        _current.value = null
    }

    /** Burooj tapped how [call] felt, or passed: don't ask about it again. */
    fun feltAnswered(call: EndedCall) {
        _lastEnded.compareAndSet(call, null)
    }
}
