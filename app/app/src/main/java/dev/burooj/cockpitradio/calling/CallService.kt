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
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    /** Keeps the notification on the bot the running call is with (T-253). */
    private var follow: NotificationFollow? = null
    /** Who the call being started is with, for the notification while there is no call yet. */
    private var startingName: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = Calls.current.value
        val feel = FeelStore.get(this).current
        // Started with startForegroundService, so it goes foreground first in every case, then
        // stops at once when there is no call for the intent to act on.
        when (intent?.action) {
            ACTION_START -> start(
                intent.getStringExtra(EXTRA_BOT) ?: "otto",
                intent.getStringExtra(EXTRA_NAME),
                VoiceEngine.fromId(intent.getStringExtra(EXTRA_ENGINE)) ?: feel.voiceEngine,
                intent.getStringExtra(EXTRA_VOICE),
                handsFree = intent.getBooleanExtra(EXTRA_HANDS_FREE, feel.handsFree),
                proofAudio = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_PROOF_AUDIO) else null,
                proofFeedback = BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_PROOF_FEEDBACK, false),
            )
            ACTION_TALK -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                // No call yet but a start still looking up the voice: Talk has nothing to do, and
                // must not stop the start it arrived in the middle of. Only End does that.
                if (call != null) call.talk() else if (!starting) stopNow()
            }
            ACTION_END -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                call?.end() ?: stopNow()
            }
            else -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                if (call == null && !starting) stopNow()
            }
        }
        return START_NOT_STICKY
    }

    /** Stopped from outside (by the system, or the app's process going down): end the call too. */
    override fun onDestroy() {
        scope.cancel()
        setStarting(false)
        Calls.current.value?.end()
        super.onDestroy()
    }

    /** A start that is still looking up its voice is a call to everything that waits for calls (the update hold, T-247). */
    private fun setStarting(on: Boolean) {
        starting = on
        Calls.starting(on)
    }

    private fun stopNow() {
        // An End that comes while the call is still looking up its bot's voice stops that start too,
        // so no call begins in a service that is already stopping.
        startJob?.cancel()
        follow?.end { }
        follow = null
        setStarting(false)
        startingName = null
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
        setStarting(true)
        startingName = botName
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
            try {
                begin(backend, botId, botName, withContext(Dispatchers.IO) { voiceLookup(backend, botId, engine) }, engine, proof)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing above this job would catch it, and no call exists to keep the service for.
                // Not an Error (running out of memory, a missing library): those are not ours to hide.
                Log.e(TAG, "the call didn't start", e)
                stopNow()
            }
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
                // This runs off the main thread: the notification stops being re-posted first (waiting for
                // a post in flight), so a late switch can't bring it back after it is removed.
                val stop = { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                follow?.end(stop) ?: stop()
            },
            engine,
            settings = FeelStore.get(this).current.callSettings().copy(handsFree = proof.handsFree),
            input = proofFiles?.let { files -> { clock, endCall -> FileInput(files, clock, onDone = endCall) } },
            dryRun = proofFiles != null,
            feedbackInDryRun = proof.feedback,
        )
        Calls.started(runtime)
        // A switch moves the call to another bot (the call screen follows); the notification does too.
        // Posted again under the same id, so the foreground service and its types are left alone.
        follow = NotificationFollow(scope, runtime.state.map { it.botName }) { name ->
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(name))
        }
        setStarting(false)
        startingName = null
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

        /** Debug proofs: `--ez proof_feedback true` sends a proof call's Feel feedback to the intake (T-214). */
        const val EXTRA_PROOF_FEEDBACK = "proof_feedback"

        /** Debug and proofs: `--es engine kokoro|supertonic` speaks this call with that engine. */
        const val EXTRA_ENGINE = "engine"

        /**
         * The bot's voice for the engine the call speaks with, as the bot list gave it (empty for the
         * engine's default). Absent: the service asks the backend for the bot list itself.
         */
        const val EXTRA_VOICE = "voice"

        /** How an adb or proof start finds the bot's voice; a test swaps it for one it can hold still. */
        @VisibleForTesting
        internal var voiceLookup: suspend (Backend, String, VoiceEngine) -> String = ::lookupVoice
        private const val CHANNEL = "calls"
        private const val NOTIFICATION_ID = 21
        private const val TAG = "RadioCallService"

        /** The intent that starts a call; [voice] null leaves the voice for the service to look up. */
        internal fun startIntent(context: Context, botId: String, botName: String, voice: String?, engine: VoiceEngine? = null): Intent =
            Intent(context, CallService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_BOT, botId).putExtra(EXTRA_NAME, botName)
                .apply { if (voice != null) putExtra(EXTRA_VOICE, voice) }
                // The voice was looked up for this engine: the call must speak with the same one.
                .apply { if (engine != null) putExtra(EXTRA_ENGINE, engine.id) }

        /** The call button's intent: [bot]'s voice for [engine], the one the call speaks with, so no lookup is needed. */
        internal fun startIntentFor(context: Context, bot: Bot, engine: VoiceEngine): Intent =
            startIntent(context, bot.id, bot.name, engine.voiceFor(bot), engine)

        /** Start a call with [bot] in [engine]'s voice for it, from the call button. */
        fun start(context: Context, bot: Bot, engine: VoiceEngine) = send(context, startIntentFor(context, bot, engine))

        fun start(context: Context, botId: String, botName: String, voice: String? = null, engine: VoiceEngine? = null) =
            send(context, startIntent(context, botId, botName, voice, engine))

        fun talk(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_TALK))

        fun end(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_END))

        private fun send(context: Context, intent: Intent) = ContextCompat.startForegroundService(context, intent)
    }
}

/** The call that is running, if any, and the last one to end, until Burooj says how it felt (T-214). */
object Calls {
    private val _current = MutableStateFlow<CallRuntime?>(null)
    private val _starting = MutableStateFlow(false)
    val current: StateFlow<CallRuntime?> = _current.asStateFlow()

    /** Whether a call is running, or starting. */
    val active: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.combine(_current, _starting) { call, starting -> call != null || starting }

    private val _lastEnded = MutableStateFlow<EndedCall?>(null)
    val lastEnded: StateFlow<EndedCall?> = _lastEnded.asStateFlow()

    internal fun starting(on: Boolean) {
        _starting.value = on
    }

    internal fun started(runtime: CallRuntime) {
        _lastEnded.value = null
        _current.value = runtime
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

/**
 * Keeps the call's notification naming the bot the call is with (T-253): [show] is called with each name
 * after the one the call began with, so a switch ("Rose, what's for dinner") and a switch back both show.
 */
internal fun CoroutineScope.followCallBot(names: Flow<String>, show: (String) -> Unit): Job =
    launch { names.distinctUntilChanged().drop(1).collect(show) }

/**
 * The notification's follower, with an end that is safe from any thread (PR #48 round 2): a call ends on
 * a background thread while a switch posts from the main one, and cancelling the job alone can leave a
 * post in flight that lands after the notification was removed. Each post and [end]'s close take the same
 * lock, so [end] waits for a post that is running and no post starts after it; [stop] (removing the
 * notification) runs only after that.
 */
internal class NotificationFollow(scope: CoroutineScope, names: Flow<String>, private val post: (String) -> Unit) {
    private val lock = Any()
    private var open = true
    private val job = scope.followCallBot(names) { name -> synchronized(lock) { if (open) post(name) } }

    fun end(stop: () -> Unit) {
        synchronized(lock) { open = false }
        job.cancel()
        stop()
    }
}
