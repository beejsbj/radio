package dev.burooj.cockpitradio.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Foreground service that keeps the microphone and playback alive while Radio is listening.
 *
 * Completely independent of the MCP server service (`McpServerService`): Radio can listen and
 * speak with the MCP server stopped.
 */
class VoiceService : Service() {
    /** What he wants of the conversation, done outside the app's screen. */
    enum class Ask {
        /** "Stop" on the notification. */
        STOP,

        /** He swiped the app away. */
        APP_CLOSED,
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        sent.tryEmit(Ask.APP_CLOSED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                sent.tryEmit(Ask.STOP)
                active = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            else -> {
                ensureChannel()
                val notification = buildNotification()
                val type =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        0
                    }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                    active = true
                } catch (e: Exception) {
                    Log.w(TAG, "could not start microphone foreground service: ${e.javaClass.simpleName}")
                    active = false
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "Radio voice",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while Radio is listening on the microphone"
                setShowBadge(false)
                setSound(null, null)
            }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Radio is listening")
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
            ).setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    companion object {
        private const val TAG = "RadioVoiceService"
        private const val CHANNEL_ID = "radio_voice"
        private const val NOTIFICATION_ID = 4111
        private const val ACTION_START = "dev.burooj.cockpitradio.voice.START"
        private const val ACTION_STOP = "dev.burooj.cockpitradio.voice.STOP"

        private val sent = MutableSharedFlow<Ask>(extraBufferCapacity = 4)

        /** For whoever holds the conversation. */
        val asks: SharedFlow<Ask> = sent.asSharedFlow()

        @Volatile
        var active: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, VoiceService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "start skipped: ${it.javaClass.simpleName}") }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceService::class.java)) }
        }
    }
}
