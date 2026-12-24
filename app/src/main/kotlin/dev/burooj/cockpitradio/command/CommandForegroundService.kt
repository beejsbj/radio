package dev.burooj.cockpitradio.command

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
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.danielealbano.androidremotecontrolmcp.ui.MainActivity

/**
 * App-scoped foreground service for Command mode.
 *
 * Keeps listening, acting on other apps, and speaking alive when another app is in front,
 * with a persistent notification carrying a Stop action.
 *
 * A13: Falls back to `mediaPlayback` alone when `RECORD_AUDIO` isn't granted so typed commands
 * never crash `startForeground`, and ignores `stop()` when `start()` was never called.
 */
class CommandForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                onStopRequested?.invoke()
                active = false
                started = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            else -> {
                val status = intent?.getStringExtra(EXTRA_STATUS) ?: "Command mode active"
                ensureChannel()
                val notification = buildNotification(status)
                val hasMic =
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                val type =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        if (hasMic) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        } else {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        }
                    } else {
                        0
                    }
                try {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
                    active = true
                } catch (e: Exception) {
                    Log.w(TAG, "could not start command foreground service: ${e.javaClass.simpleName}")
                    active = false
                    started = false
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        started = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "Radio command mode",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while Radio is listening and operating apps"
                setShowBadge(false)
                setSound(null, null)
            }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                1,
                Intent(this, CommandForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Radio")
            .setContentText(status)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "CommandFgService"
        private const val CHANNEL_ID = "radio_command"
        private const val NOTIFICATION_ID = 4113
        const val ACTION_START = "dev.burooj.cockpitradio.command.START"
        const val ACTION_STOP = "dev.burooj.cockpitradio.command.STOP"
        const val EXTRA_STATUS = "status"

        @Volatile
        var active: Boolean = false
            private set

        @Volatile
        private var started: Boolean = false

        /** Running, or asked to and not refused yet. */
        val isUp: Boolean get() = started || active

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        fun start(
            context: Context,
            status: String = "Command mode active",
        ): Boolean {
            val intent =
                Intent(context, CommandForegroundService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_STATUS, status)
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                started = true
                true
            }.getOrElse {
                started = false
                Log.w(TAG, "start skipped: ${it.javaClass.simpleName}")
                false
            }
        }

        fun stop(context: Context) {
            if (!started && !active) return
            started = false
            runCatching { context.stopService(Intent(context, CommandForegroundService::class.java)) }
        }
    }
}
