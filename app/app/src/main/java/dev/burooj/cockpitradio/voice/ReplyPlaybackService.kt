package dev.burooj.cockpitradio.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.calling.lookupVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Speaks a bot's voice reply while Radio is closed (T-224): started by a tap on the reply's notification,
 * or by a push when a headset is connected or the speaker is allowed. A foreground service of type media
 * playback with a silent notification, which stops itself when the last reply has been spoken.
 *
 * It is handed the reply's words and the bot's id only. Nothing is written, and the words are not logged.
 */
class ReplyPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ReplyPlayer? = null
    private var watchingCalls = false

    /** The start Android last handed this service; a stop for an older one is ignored, so a start that arrives as it stops is not cut off. */
    private var lastStartId = 0

    /** The names of the bots whose replies this service was started for, so a failure names the right one. */
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>() // written on Main, read when a problem is reported (any thread)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started with startForegroundService, so it goes foreground first, whatever the intent says.
        val botId = intent?.getStringExtra(EXTRA_BOT).orEmpty()
        val name = intent?.getStringExtra(EXTRA_NAME) ?: botId.replaceFirstChar { it.uppercase() }
        lastStartId = startId
        if (botId.isNotEmpty()) names[botId] = name
        goForeground(name)
        val messageId = intent?.getStringExtra(EXTRA_MESSAGE_ID)
        val text = intent?.getStringExtra(EXTRA_TEXT)
        if (intent?.action != ACTION_PLAY || botId.isEmpty() || messageId == null || text.isNullOrBlank()) {
            // A start with nothing to play (stale or broken). It must not end a reply that is playing; the player's idle
            // callback stops the service later, with this start's id (recorded above), which is the latest, so Android honours it.
            if (player?.isIdle != false) stopNow()
            return START_NOT_STICKY
        }
        // A call has the audio: an older notification's tap must not speak over it either.
        if (callRunning()) {
            Log.i(TAG, "A call is running: not speaking a voice reply")
            stopNow()
            return START_NOT_STICKY
        }
        val backend = RadioGraph.get(applicationContext).backend
        val engine = dev.burooj.cockpitradio.feel.FeelStore.get(applicationContext).current.voiceEngine
        val speaker = player ?: newPlayer(
            applicationContext, scope,
            { id -> lookupVoice(backend, id, engine) },
            engine,
            { stopNow() },
            { why ->
                val failed = player?.currentBotId ?: botId
                tellCouldntSpeak(names[failed] ?: failed.replaceFirstChar { it.uppercase() }, why)
            },
        ).also { player = it }
        speaker.play(botId, messageId, text)
        Log.i(TAG, "Playing a voice reply from $botId")
        watchForCalls()
        return START_NOT_STICKY
    }

    /**
     * A call that starts while a reply is speaking has the audio from then on: stop speaking, drop the replies still
     * queued (they stay in the conversation with their play buttons) and go away. Started only here, after the service
     * has gone foreground: a service started with startForegroundService must call startForeground before it stops
     * itself, or Android crashes the app (and the call with it).
     */
    private fun watchForCalls() {
        if (watchingCalls) return
        watchingCalls = true
        scope.launch {
            hushWhileCallRuns(callStarted()) {
                Log.i(TAG, "A call started: stopping the voice reply")
                player?.hush()
                stopNow()
            }
        }
    }

    override fun onDestroy() {
        player?.close()
        scope.cancel()
        super.onDestroy()
    }

    /** The reply can't be spoken (the speech models aren't here yet): say so where Burooj will see it, instead of staying silent. */
    private fun tellCouldntSpeak(name: String, why: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Couldn't speak $name's reply")
            .setContentText(why)
            .setStyle(NotificationCompat.BigTextStyle().bigText(why))
            .setAutoCancel(true)
            .build()
        manager.notify(PROBLEM_NOTIFICATION_ID, notification)
    }

    private fun stopNow() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        // With the id of the start last handled: if another start has arrived since, Android ignores this stop and delivers that one.
        stopSelf(lastStartId)
    }

    private fun goForeground(name: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Voice replies", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while a bot's voice reply is being spoken"
                setSound(null, null)
            },
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$name is speaking")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    companion object {
        private const val TAG = "CockpitRadioReply"
        const val ACTION_PLAY = "dev.burooj.cockpitradio.action.PLAY_REPLY"
        const val EXTRA_BOT = "bot"
        const val EXTRA_NAME = "name"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_TEXT = "text"
        private const val CHANNEL = "voice_replies_playing"
        private const val NOTIFICATION_ID = 7_224
        private const val PROBLEM_NOTIFICATION_ID = 7_225

        /** Makes the player that speaks. Tests replace it with one that has no speech models to load. */
        @Volatile var newPlayer: (Context, CoroutineScope, suspend (String) -> String, VoiceEngine, () -> Unit, (String) -> Unit) -> ReplyPlayer =
            { context, scope, voiceFor, engine, onIdle, onProblem -> ReplyPlayer.create(context, scope, voiceFor, engine, onIdle, onProblem) }

        /** Whether a call is running, as a stream. Tests replace it. */
        @Volatile var callStarted: () -> kotlinx.coroutines.flow.Flow<Boolean> =
            { dev.burooj.cockpitradio.calling.Calls.current.map { it != null }.distinctUntilChanged() }

        /** Whether a call is running, which has the audio. Tests replace it. */
        @Volatile var callRunning: () -> Boolean = { dev.burooj.cockpitradio.calling.Calls.current.value != null }

        /** The intent that plays [text], a reply from [botId]. */
        fun playIntent(context: Context, botId: String, name: String?, messageId: String, text: String): Intent =
            Intent(context, ReplyPlaybackService::class.java)
                .setAction(ACTION_PLAY)
                .putExtra(EXTRA_BOT, botId)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_MESSAGE_ID, messageId)
                .putExtra(EXTRA_TEXT, text)

        /**
         * Starts playing now, from the background. False when Android won't let a service start from here
         * (the background-start rules), in which case the caller makes the reply a notification that plays on tap.
         */
        fun start(context: Context, botId: String, name: String?, messageId: String, text: String): Boolean = try {
            context.startForegroundService(playIntent(context, botId, name, messageId, text))
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't start playback from the background: ${e.javaClass.simpleName}")
            false
        }
    }
}
