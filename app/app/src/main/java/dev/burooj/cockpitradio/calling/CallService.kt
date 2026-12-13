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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.cues.CueCatalog
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.settings.RadioSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
 */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val call = Calls.current.value
        // Started with startForegroundService, so it goes foreground first in every case, then
        // stops at once when there is no call for the intent to act on.
        when (intent?.action) {
            ACTION_START -> start(intent.getStringExtra(EXTRA_BOT) ?: "otto", intent.getStringExtra(EXTRA_NAME))
            ACTION_TALK -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                call?.talk() ?: stopNow()
            }
            ACTION_END -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                call?.end() ?: stopNow()
            }
            ACTION_DEBUG_CUE, ACTION_DEBUG_SETTING -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                debug(intent, call)
            }
            else -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                if (call == null) stopNow()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Debug builds only, for the cue proofs (T-219; this service is exported only in debug, behind
     * the shell's DUMP permission):
     *  - `-a ...DEBUG_CUE --es event heard_you|working|done|switching|needs_yes_or_no|switched_to_direct|no_signal
     *    [--es to rose --es toname Rose]`: fire that event into the running call and play its cue;
     *  - `-a ...DEBUG_SETTING [--ez cues false] [--es cue_voice af_bella|default]
     *    [--es bots otto:Otto,rose:Rose]`: change the settings store.
     */
    private fun debug(intent: Intent, call: CallRuntime?) {
        if (!BuildConfig.DEBUG) return if (call == null) stopNow() else Unit
        when (intent.action) {
            ACTION_DEBUG_CUE -> {
                val to = intent.getStringExtra(EXTRA_TO) ?: "rose"
                val toName = intent.getStringExtra(EXTRA_TO_NAME) ?: to.replaceFirstChar { it.uppercase() }
                if (call == null) return stopNow()
                // The event is "received" here: the cue's latency is measured from this moment.
                call.fireDebugCue(intent.getStringExtra(EXTRA_EVENT) ?: "", CallBot(to, toName), System.nanoTime())
            }
            else -> {
                val settings = RadioSettings.of(applicationContext)
                if (intent.hasExtra(EXTRA_CUES)) settings.setCuesEnabled(intent.getBooleanExtra(EXTRA_CUES, true))
                // "default" is the engine's default voice: `am` can't pass an empty string.
                intent.getStringExtra(EXTRA_CUE_VOICE)?.let { settings.setCueVoice(if (it == "default") "" else it) }
                // "otto:Otto,rose:Rose": the bots whose switching cues to have.
                intent.getStringExtra(EXTRA_BOTS)?.let { list ->
                    settings.rememberBots(list.split(',').mapNotNull { e -> e.split(':', limit = 2).takeIf { it.size == 2 }?.let { CueCatalog.Named(it[0], it[1]) } })
                }
                Log.i(TAG, "debug_setting cues=${settings.cuesEnabled.value} cue_voice='${settings.cueVoice.value}'")
                if (call == null) stopNow()
            }
        }
    }

    /** Stopped from outside (by the system, or the app's process going down): end the call too. */
    override fun onDestroy() {
        Calls.current.value?.end()
        super.onDestroy()
    }

    private fun stopNow() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun start(botId: String, name: String?) {
        // A second start mid-call keeps the running call's notification.
        Calls.current.value?.let { running ->
            goForeground(running.state.value.botName)
            return
        }
        val botName = name ?: botId.replaceFirstChar { it.uppercase() }
        goForeground(botName)
        val vault = DeviceKeyVault(applicationContext)
        val runtime = CallRuntime(
            applicationContext,
            HermesBackend(BuildConfig.BACKEND_URL, deviceKey = vault::key),
            // The voice engine's default voice until T-212 picks one per bot.
            CallBot(botId, botName, voice = ""),
            onEnded = {
                Calls.ended()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            },
        )
        Calls.started(runtime)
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
            .setContentText("Direct mode · tap Talk to speak")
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
        const val ACTION_DEBUG_CUE = "dev.burooj.cockpitradio.action.DEBUG_CUE"
        const val ACTION_DEBUG_SETTING = "dev.burooj.cockpitradio.action.DEBUG_SETTING"
        const val EXTRA_EVENT = "event"
        const val EXTRA_TO = "to"
        const val EXTRA_TO_NAME = "toname"
        const val EXTRA_CUES = "cues"
        const val EXTRA_CUE_VOICE = "cue_voice"
        const val EXTRA_BOTS = "bots"
        private const val CHANNEL = "calls"
        private const val NOTIFICATION_ID = 21
        private const val TAG = "RadioCallService"

        fun start(context: Context, botId: String, botName: String) = send(
            context, Intent(context, CallService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_BOT, botId).putExtra(EXTRA_NAME, botName),
        )

        fun talk(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_TALK))

        fun end(context: Context) = send(context, Intent(context, CallService::class.java).setAction(ACTION_END))

        private fun send(context: Context, intent: Intent) = ContextCompat.startForegroundService(context, intent)
    }
}

/** The call that is running, if any. */
object Calls {
    private val _current = MutableStateFlow<CallRuntime?>(null)
    val current: StateFlow<CallRuntime?> = _current.asStateFlow()

    internal fun started(runtime: CallRuntime) {
        _current.value = runtime
    }

    internal fun ended() {
        _current.value = null
    }
}
