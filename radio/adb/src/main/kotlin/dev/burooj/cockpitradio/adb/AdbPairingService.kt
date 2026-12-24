package dev.burooj.cockpitradio.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Provides the singleton [AdbClientManager] to [AdbPairingService] and [AdbPairingReceiver]
 * without requiring Hilt inside the standalone `:radio:adb` library module.
 */
object AdbRuntime {
    @Volatile
    private var manager: AdbClientManager? = null

    fun setManager(instance: AdbClientManager) {
        manager = instance
    }

    fun getManager(context: Context): AdbClientManager =
        manager ?: synchronized(this) {
            manager ?: AdbClientManager(context.applicationContext).also { manager = it }
        }
}

/**
 * Foreground service guiding on-device Wireless debugging pairing.
 *
 * Supports two phone-only code entry paths:
 * 1. Notification reply action (Shizuku style via [RemoteInput]).
 * 2. Automatic extraction from the Wireless debugging pairing dialog when Radio's
 *    accessibility service is active (via [AdbPairingObserver]).
 */
class AdbPairingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var pairingMdns: LocalAdbMdns
    private lateinit var notificationManager: NotificationManager
    private var portJob: Job? = null
    private var timeoutJob: Job? = null
    private val pairingInFlight = AtomicBoolean(false)
    private val attemptedCodes = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var latestPort: Int? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureChannel()
        pairingMdns = LocalAdbMdns(this, LocalAdbMdns.TLS_PAIRING)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPairingSession(null)
                return START_NOT_STICKY
            }

            ACTION_SUBMIT_CODE -> {
                val replyCode =
                    RemoteInput
                        .getResultsFromIntent(intent)
                        ?.getCharSequence(KEY_PAIRING_CODE)
                        ?.toString()
                        ?: intent.getStringExtra(EXTRA_PAIRING_CODE)
                val explicitPort = intent.getIntExtra(EXTRA_PAIRING_PORT, -1).takeIf { it > 0 }
                if (!replyCode.isNullOrBlank()) {
                    startPairingAttempt(replyCode, explicitPort, fromAccessibility = false)
                }
                return START_NOT_STICKY
            }

            else -> {
                startPairingSession()
                return START_NOT_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        AdbPairingObserver.setListener(null)
        AdbRuntime.getManager(this).setPairingActive(false)
        portJob?.cancel()
        pairingMdns.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startPairingSession() {
        attemptedCodes.clear()
        val manager = AdbRuntime.getManager(this)
        manager.setPairingActive(true)
        val initial = buildWaitingNotification(port = null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, initial)
        }

        pairingMdns.start()
        // An abandoned session would keep the multicast lock and keep reading windows for ever.
        timeoutJob?.cancel()
        timeoutJob =
            serviceScope.launch {
                delay(PAIRING_SESSION_TIMEOUT_MS)
                withContext(Dispatchers.Main) { stopPairingSession(null) }
            }
        portJob?.cancel()
        portJob =
            serviceScope.launch {
                pairingMdns.port.collectLatest { port ->
                    latestPort = port
                    if (!pairingInFlight.get()) {
                        notificationManager.notify(NOTIFICATION_ID, buildWaitingNotification(port))
                    }
                }
            }

        AdbPairingObserver.setListener { packageName, texts ->
            if (pairingInFlight.get()) return@setListener
            PairingCodeExtractor.extractConnectPort(packageName, texts)?.let { connectPort ->
                AdbRuntime.getManager(this).recordConnectPort(connectPort)
            }
            val extracted = PairingCodeExtractor.extract(packageName, texts) ?: return@setListener
            if (!shouldAttemptPairingCode(extracted.code, fromAccessibility = true, attemptedCodes)) {
                return@setListener
            }
            Log.i(TAG, "Captured pairing code from accessibility window (port=${extracted.port})")
            startPairingAttempt(extracted.code, extracted.port, fromAccessibility = true)
        }
    }

    private fun startPairingAttempt(
        code: String,
        explicitPort: Int?,
        fromAccessibility: Boolean,
    ) {
        if (!pairingInFlight.compareAndSet(false, true)) return
        if (fromAccessibility) {
            attemptedCodes.add(code.filter { it.isDigit() })
        }
        notificationManager.notify(NOTIFICATION_ID, buildProgressNotification())
        serviceScope.launch {
            val port = explicitPort ?: latestPort ?: pairingMdns.awaitPort(PAIRING_PORT_WAIT_MS, stopAfter = false)
            if (port == null) {
                pairingInFlight.set(false)
                val msg = "No Wireless debugging pairing port found. Keep the pairing dialog open and try again."
                notificationManager.notify(NOTIFICATION_ID, buildEnterCodeNotification(msg))
                return@launch
            }
            val result = AdbRuntime.getManager(this@AdbPairingService).pair(code, port)
            pairingInFlight.set(false)
            result.fold(
                onSuccess = { outcome ->
                    val text =
                        if (outcome.writeSecureSettingsGranted) {
                            getString(R.string.radio_adb_pair_succeeded_with_settings)
                        } else {
                            getString(R.string.radio_adb_pair_succeeded)
                        }
                    stopPairingSession(buildSuccessNotification(text))
                },
                onFailure = { error ->
                    val msg = getString(R.string.radio_adb_pair_failed, error.message ?: "unknown error")
                    notificationManager.notify(NOTIFICATION_ID, buildEnterCodeNotification(msg))
                },
            )
        }
    }

    private fun stopPairingSession(finalNotification: Notification?) {
        AdbPairingObserver.setListener(null)
        AdbRuntime.getManager(this).setPairingActive(false)
        portJob?.cancel()
        timeoutJob?.cancel()
        pairingMdns.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (finalNotification != null) {
            notificationManager.notify(RESULT_NOTIFICATION_ID, finalNotification)
        }
        stopSelf()
    }

    private fun ensureChannel() {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.radio_adb_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = getString(R.string.radio_adb_channel_description)
            }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildWaitingNotification(port: Int?): Notification =
        buildEnterCodeNotification(
            if (port != null) {
                getString(R.string.radio_adb_pair_found_port, port)
            } else {
                getString(R.string.radio_adb_pair_waiting)
            },
        )

    /** Takes a code and can be cancelled. A failed attempt shows this too, so the next try needs no restart. */
    private fun buildEnterCodeNotification(text: String): Notification {
        val remoteInput =
            RemoteInput
                .Builder(KEY_PAIRING_CODE)
                .setLabel(getString(R.string.radio_adb_pair_reply_hint))
                .build()
        val replyIntent =
            Intent(this, AdbPairingReceiver::class.java).apply {
                action = ACTION_SUBMIT_CODE
            }
        val replyPendingIntent =
            PendingIntent.getBroadcast(
                this,
                REQUEST_REPLY,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        val replyAction =
            NotificationCompat.Action
                .Builder(
                    android.R.drawable.ic_menu_send,
                    getString(R.string.radio_adb_pair_reply_action),
                    replyPendingIntent,
                ).addRemoteInput(remoteInput)
                .build()
        val stopIntent = Intent(this, AdbPairingService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent =
            PendingIntent.getService(
                this,
                REQUEST_STOP,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.radio_adb_pair_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(replyAction)
            .addAction(0, getString(R.string.radio_adb_pair_cancel), stopPendingIntent)
            .build()
    }

    private fun buildProgressNotification(): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.radio_adb_pair_title))
            .setContentText(getString(R.string.radio_adb_pair_in_progress))
            .setOngoing(true)
            .build()

    private fun buildSuccessNotification(message: String): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.radio_adb_pair_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

    companion object {
        const val CHANNEL_ID = "radio_adb_pairing"
        const val NOTIFICATION_ID = 4201
        const val RESULT_NOTIFICATION_ID = 4202
        const val KEY_PAIRING_CODE = "adb_pairing_code"
        const val ACTION_START = "dev.burooj.cockpitradio.adb.START_PAIRING"
        const val ACTION_STOP = "dev.burooj.cockpitradio.adb.STOP_PAIRING"
        const val ACTION_SUBMIT_CODE = "dev.burooj.cockpitradio.adb.SUBMIT_PAIRING_CODE"
        const val EXTRA_PAIRING_CODE = "pairing_code"
        const val EXTRA_PAIRING_PORT = "pairing_port"
        private const val REQUEST_REPLY = 101
        private const val REQUEST_STOP = 102
        private const val PAIRING_PORT_WAIT_MS = 10_000L
        private const val PAIRING_SESSION_TIMEOUT_MS = 5 * 60_000L
        private const val TAG = "RadioAdbPairing"

        internal fun shouldAttemptPairingCode(
            code: String,
            fromAccessibility: Boolean,
            attempted: MutableSet<String>,
        ): Boolean {
            val normalized = code.filter { it.isDigit() }
            if (normalized.isEmpty()) return false
            return if (fromAccessibility) normalized !in attempted else true
        }

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }
}

class AdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != AdbPairingService.ACTION_SUBMIT_CODE) return
        val code =
            RemoteInput
                .getResultsFromIntent(intent)
                ?.getCharSequence(AdbPairingService.KEY_PAIRING_CODE)
                ?.toString()
                ?: intent.getStringExtra(AdbPairingService.EXTRA_PAIRING_CODE)
                ?: return
        val forward =
            Intent(context, AdbPairingService::class.java).apply {
                action = AdbPairingService.ACTION_SUBMIT_CODE
                putExtra(AdbPairingService.EXTRA_PAIRING_CODE, code)
                val port = intent.getIntExtra(AdbPairingService.EXTRA_PAIRING_PORT, -1)
                if (port > 0) putExtra(AdbPairingService.EXTRA_PAIRING_PORT, port)
                RemoteInput.getResultsFromIntent(intent)?.let { bundle ->
                    RemoteInput.addResultsToIntent(
                        arrayOf(RemoteInput.Builder(AdbPairingService.KEY_PAIRING_CODE).build()),
                        this,
                        bundle,
                    )
                }
            }
        context.startService(forward)
    }
}
