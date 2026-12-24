package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.EntryPoints
import dev.burooj.cockpitradio.voice.MicrophoneOwnership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Listens for Radio's names while no conversation is open, also with the screen off and Radio closed.
 *
 * It stays up while the switch isn't off, even when there's no headset and the microphone is closed: only a running app
 * notices a headset, and only a service like this one may open the microphone with the screen off. So its notification is
 * always there while it can listen. If that is swiped away it comes back, and if notifications are blocked it stops.
 */
class WakeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val parts by lazy { EntryPoints.get(applicationContext, WakeParts::class.java) }
    private lateinit var headsets: Headsets
    private var model: WakeModel? = null
    private var ear: WakeEar? = null
    private var names = emptyList<WakeName>()

    /** The names being listened for, or null when not listening. */
    private var listeningFor: List<WakeName>? = null

    /** Which start of [ear] is the present one, so the end of an earlier one changes nothing. */
    private var turn = 0
    private val retries = WakeRetries()
    private var retry: Job? = null
    private var stopping = false
    private var status = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        headsets = Headsets(this, ::refresh)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_OFF) {
            parts.settings().setWhen(WakeWhen.OFF)
            stop()
            return START_NOT_STICKY
        }
        if (!goForeground()) return START_NOT_STICKY
        stopping = false
        // Radio was opened, or the prompt was tapped: Android may give the microphone back now, so don't wait to try.
        retry?.cancel()
        retry = null
        retries.hearing()
        if (ear == null) begin() else refresh()
        return START_STICKY
    }

    private fun begin() {
        ear = WakeEar(MicrophoneOwnership, parts.ownVoice(), openSpotter = { checkNotNull(model).open(it) })
        headsets.start()
        ContextCompat.registerReceiver(this, blocked, BLOCKED, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch {
            combine(parts.settings().added, parts.target().botNames) { added, bots ->
                WakeSettings.BUILT_IN + added + bots.map(WakeSettings::named)
            }.distinctUntilChanged().collect {
                names = it
                refresh()
            }
        }
        scope.launch { parts.settings().whenToListen.collect { refresh() } }
        scope.launch { MicrophoneOwnership.voiceSessionActive.collect { refresh() } }
        scope.launch {
            model =
                withContext(Dispatchers.IO) {
                    runCatching { WakeModel.load(applicationContext) }
                        .onFailure { Log.w(TAG, "no wake model: ${it.javaClass.simpleName}") }
                        .getOrNull()
                }
            refresh()
        }
    }

    override fun onDestroy() {
        ear?.let {
            it.cancel()
            headsets.stop()
            unregisterReceiver(blocked)
        }
        scope.cancel()
        super.onDestroy()
    }

    private val blocked =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                // Swiped away: Android 14 and later allow that. It comes back for as long as Radio can listen.
                if (intent.action == ACTION_SWIPED) show(status, always = true)
                refresh()
            }
        }

    /** Looks at everything again, and starts or stops listening to match. */
    private fun refresh() {
        if (stopping) return
        val whenToListen = parts.settings().whenToListen.value
        val act =
            WakePolicy.decide(
                WakePolicy.Now(
                    whenToListen = whenToListen,
                    headsetOrCar = headsets.connected(),
                    micAllowed = micAllowed(this),
                    notificationShown = notificationsAllowed(this),
                    talking = MicrophoneOwnership.voiceSessionActive.value,
                    modelReady = model != null,
                ),
            )
        when (act) {
            WakePolicy.Act.STOP -> {
                stop()
            }

            WakePolicy.Act.WAIT -> {
                hush()
                show(if (MicrophoneOwnership.voiceSessionActive.value) TALKING else WAITING_FOR_HEADSET)
            }

            WakePolicy.Act.LISTEN -> {
                if (retry?.isActive != true && listeningFor != names) listen()
            }
        }
    }

    private fun listen() {
        val phrases = WakePhrases(names).spell(checkNotNull(model).spelling)
        val mine = ++turn
        listeningFor = names
        Log.i(TAG, "listening for ${phrases.phrases.size} phrases")
        // After a failure, don't claim to listen until something is heard.
        if (!retries.failing) show(LISTENING)
        ear?.start(
            phrases,
            onWoken = { name -> scope.launch { parts.target().woken(name.name) } },
            onEnd = { end ->
                scope.launch {
                    if (listeningFor == null || turn != mine) return@launch // stopped from here, or listening for other names by now
                    listeningFor = null
                    if (end is WakeEar.End.Failed) failed(end.why) else refresh()
                }
            },
            onHearing = {
                scope.launch {
                    if (!retries.failing || turn != mine) return@launch
                    retries.hearing()
                    getSystemService(NotificationManager::class.java).cancel(TAP_NOTIFICATION_ID)
                    if (listeningFor != null) show(LISTENING)
                }
            },
        )
    }

    private fun failed(why: String) {
        val next = retries.failed()
        Log.w(TAG, "$why; trying again in ${next.waitMs} ms")
        show(MIC_BUSY)
        if (next.askForTap) askForTap(this, "Another app may be using the microphone. Tap to try now.")
        retry =
            scope.launch {
                delay(next.waitMs)
                retry = null
                refresh()
            }
    }

    private fun hush() {
        if (listeningFor == null) return
        listeningFor = null
        ear?.stop()
    }

    private fun stop() {
        stopping = true
        retry?.cancel()
        hush()
        ear?.cancel()
        getSystemService(NotificationManager::class.java).cancel(TAP_NOTIFICATION_ID)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun show(
        text: String,
        always: Boolean = false,
    ) {
        if (text == status && !always) return
        status = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun goForeground(): Boolean =
        try {
            if (status.isEmpty()) status = WAITING_FOR_HEADSET
            channel(this)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            getSystemService(NotificationManager::class.java).cancel(TAP_NOTIFICATION_ID)
            true
        } catch (e: RuntimeException) {
            // From the background, Android 12 and later may refuse, and 14 and later do.
            Log.w(TAG, "not allowed to listen from here: ${e.javaClass.simpleName}")
            stopSelf()
            askForTap(this)
            false
        }

    private fun notification(text: String): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Radio")
            .setContentText(text)
            .setContentIntent(openRadio(this))
            .addAction(0, "Turn off", PendingIntent.getService(this, 2, intent(this).setAction(ACTION_OFF), PendingIntent.FLAG_IMMUTABLE))
            .setDeleteIntent(
                PendingIntent.getBroadcast(this, 3, Intent(ACTION_SWIPED).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE),
            ).setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    companion object {
        private const val TAG = "RadioWake"
        private const val CHANNEL_ID = "radio_wake"
        private const val NOTIFICATION_ID = 4116
        private const val TAP_NOTIFICATION_ID = 4117
        private const val ACTION_OFF = "dev.burooj.cockpitradio.wake.OFF"
        private const val ACTION_SWIPED = "dev.burooj.cockpitradio.wake.SWIPED"

        private const val LISTENING = "Listening for “Hey Radio”"
        private const val WAITING_FOR_HEADSET = "Listens for its name with a headset or in the car"
        private const val TALKING = "Talking with you"
        private const val MIC_BUSY = "Can't listen: another app has the microphone"

        private val BLOCKED =
            IntentFilter().apply {
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(ACTION_SWIPED)
            }

        /** Starts listening if he wants that. When Android won't allow it from here, it asks him for one tap. */
        fun start(context: Context) {
            val settings = EntryPoints.get(context.applicationContext, WakeParts::class.java).settings()
            if (settings.whenToListen.value == WakeWhen.OFF || !micAllowed(context) || !notificationsAllowed(context)) return
            try {
                ContextCompat.startForegroundService(context, intent(context))
            } catch (e: IllegalStateException) {
                Log.w(TAG, "not allowed to start from here: ${e.javaClass.simpleName}")
                askForTap(context)
            }
        }

        private fun intent(context: Context) = Intent(context, WakeService::class.java)

        fun micAllowed(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        fun notificationsAllowed(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        private fun channel(context: Context) {
            val channel =
                NotificationChannel(CHANNEL_ID, "Listening for its name", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Radio can hear its name. Without it, Radio doesn't listen."
                    setShowBadge(false)
                }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        private fun openRadio(context: Context): PendingIntent? =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 1, it, PendingIntent.FLAG_IMMUTABLE)
            }

        private fun askForTap(
            context: Context,
            why: String = "Android needs one tap here first",
        ) {
            channel(context)
            val listen = PendingIntent.getForegroundService(context, 4, intent(context), PendingIntent.FLAG_IMMUTABLE)
            val notification =
                NotificationCompat
                    .Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("Radio can't hear its name yet")
                    .setContentText(why)
                    .setContentIntent(listen)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()
            context.getSystemService(NotificationManager::class.java).notify(TAP_NOTIFICATION_ID, notification)
        }
    }
}

/** After a restart or an update, Radio listens again without being opened, as far as Android allows. */
class WakeRestart : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) WakeService.start(context)
    }
}
