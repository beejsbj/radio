package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.calling.Source
import dev.burooj.cockpitradio.call.ListeningInputs
import dev.burooj.cockpitradio.call.ListeningPolicy
import dev.burooj.cockpitradio.call.WakeCapture
import dev.burooj.cockpitradio.call.WakeListener
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.call.WakeTarget
import dev.burooj.cockpitradio.feel.FeelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wake phrases (T-220; spec user stories 1 to 3, 7, 8): "Hey Otto", "Hey Radio". It decides nothing about
 * the microphone itself: every change of the Feel switch, the headset, the permission or a call goes to
 * [WakeListener.update], and only the listener opens the microphone, only when [dev.burooj.cockpitradio.call.ListeningPolicy]
 * says so. With no headset and the default setting nothing here ever creates an `AudioRecord`.
 *
 * It is a foreground service of type `microphone`, started while Radio is in front (Android 14 and later
 * refuses to start one from the background, and "tap to start" from a notification is the only other way).
 * It stays up while the Feel switch is not Off, even with no headset and the microphone closed, because:
 *  - only a running process hears a headset connect (an AudioDeviceCallback needs no extra permission);
 *  - a service of this type is what lets a call started from the pocket, by a wake phrase, open the
 *    microphone from the background (the process holds the capability, not the call's own service).
 * Its notification is [QuickStart]'s, so the lock-screen "Start call" button is there while it runs.
 *
 * Nothing is recorded: [MicCapture] feeds frames to the spotter and drops them.
 */
class WakeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var listener: WakeListener
    private lateinit var headsets: HeadsetWatcher
    private val spotter = SpotterSlot<LoadedSpotter>()
    private val handler = Handler(Looper.getMainLooper())
    private var spotterLoaded = false

    /** The keyword bundle has been looked for (loaded or not), and the service has refreshed with the answer. */
    @VisibleForTesting
    internal val spotterReady: Boolean get() = spotterLoaded
    private var callActive = false
    private var observing = false
    private var destroyed = false

    // From stop() until a new start: nothing here may open the microphone or say it is listening, however the
    // settings, a headset or a retry change meanwhile (T-293: PR #8 round 5, Opus (g) and Haiku).
    private var stopping = false
    private var statusShown = ""
    private var listeningSince = 0L

    // Whether the last refresh saw the microphone open. A run can end off the main thread (a wake phrase takes the
    // capture there), so an end is found against this, not against the listener just before the update (#29 round 2).
    private var sawListening = false
    private val wakes = AtomicInteger()

    // After the microphone stopped by itself: how many times in a row, and whether a retry is due ("Paused").
    private var failures = 0
    private var paused = false
    private val retry = Runnable { paused = false; refresh() }
    private val openFailed = Runnable { backOff(ran = false, "the microphone could not be opened") }
    private val settle = Runnable { settleWake() }

    override fun onBind(intent: Intent?): IBinder? = null

    // Android says when the channel or the app is blocked: look again at once, not at the next event (PR #8, round 4).
    private val blockWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private var watchingBlocks = false

    override fun onCreate() {
        super.onCreate()
        running = this
        // The only place a capture is opened from: the listener's, when the policy says so.
        listener = WakeListener(::openCapture, ::startCall)
        headsets = HeadsetWatcher(this, ::refresh)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A start after stop() (switched Off, then on again, before onDestroy) is the same instance, listening again:
        // it is the running service once more, so a swipe brings its notification back (T-293 item 1, Haiku).
        stopping = false
        running = this
        // Every start must call startForeground again; saying what the notification says already, so it doesn't flicker.
        if (!goForeground(statusShown.ifEmpty { "Starting" })) return START_NOT_STICKY
        if (!observing) {
            observing = true
            headsets.start()
            ContextCompat.registerReceiver(
                this, blockWatcher,
                IntentFilter().apply {
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            watchingBlocks = true
            FeelStore.get(this).settings.onEach { refresh() }.launchIn(scope)
            Calls.active.onEach { active -> callActive = active; refresh() }.launchIn(scope)
            // The bundle is a few MB of model: load it off the main thread, then listen if the policy says so.
            scope.launch {
                // The slot is offered inside the IO block: if the service stopped meanwhile, the spotter is closed there
                // and then, rather than lost when the cancelled coroutine returns.
                withContext(Dispatchers.IO) {
                    spotter.offer(loadSpotter(filesDir) { e -> Log.w(TAG, "the keyword bundle could not be loaded: ${e.javaClass.simpleName}") })
                }
                spotterLoaded = true
                if (spotter.current == null) Log.w(TAG, "wake phrases off: no usable keyword bundle with wake phrases on the phone")
                refresh()
            }
        }
        refresh()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (running === this) running = null
        if (watchingBlocks) unregisterReceiver(blockWatcher)
        if (observing) headsets.stop()
        handler.removeCallbacks(retry)
        handler.removeCallbacks(settle)
        handler.removeCallbacks(openFailed)
        listener.shutDown()
        spotter.close()
        scope.cancel()
        super.onDestroy()
    }

    /** Re-read the phone's state and tell the listener; stop the service when there is nothing left to wait for. */
    private fun refresh() {
        if (stopping || destroyed) return
        val setting = FeelStore.get(this).current.wakeListening
        val micAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // Wake listening never holds the microphone without its notification; the Feel page says why (PR #8, round 3).
        if (setting == WakeListening.Off || !micAllowed) {
            stop()
            return
        }
        val notificationShown = QuickStart.blockedReason(this) == null
        val inputs = ListeningInputs(
            setting = setting,
            headsetOrCar = headsets.connected(),
            // Without the bundle there is nothing to hear with, so the microphone stays shut.
            micAllowed = micAllowed && spotterLoaded && spotter.current != null,
            callRunning = callActive,
            // The policy decides, so a blocked notification closes the capture there; the service then stops too.
            notificationShown = notificationShown,
        )
        // Nothing to try again for while the policy wouldn't listen anyway (the headset gone): not "Paused" (T-293 part 3).
        if (paused && !ListeningPolicy.shouldListen(inputs)) {
            paused = false
            handler.removeCallbacks(retry)
        }
        listener.update(inputs.copy(micAllowed = inputs.micAllowed && !paused))
        if (!notificationShown) {
            stop()
            return
        }
        val listening = listener.listening
        if (listening && !sawListening) listeningSince = android.os.SystemClock.elapsedRealtime()
        if (!listening && sawListening) {
            // A capture that ran a while was healthy, however it ended (a stop, the policy, a wake phrase): a later
            // refusal starts the back-off over (T-293 part 3).
            if (android.os.SystemClock.elapsedRealtime() - listeningSince > STABLE_MS) failures = 0
            // Numbers only, for the false-wake and battery proofs (docs/proof/T-220): never what was said.
            Log.i(TAG, "wake-listening-stopped listenedS=${(android.os.SystemClock.elapsedRealtime() - listeningSince) / 1000} wakes=${wakes.get()}")
        }
        sawListening = listening
        showStatus(
            when {
                listening -> LISTENING
                spotterLoaded && spotter.current == null -> "Wake phrases unavailable"
                paused -> "Paused: microphone unavailable"
                else -> "Ready"
            },
        )
    }

    private fun openCapture(): WakeCapture? {
        val spotter = spotter.current ?: return null
        // Android refused the microphone (another app has it, or it won't initialise): try again like a capture that
        // failed, rather than sit showing "Ready" (CodeRabbit, PR #8). Posted: this runs inside the listener's update.
        return openMic(spotter, ::heard, ::stopped) ?: null.also {
            // Paused at once, not only when the posted back-off runs: a refresh already queued ahead of it would
            // otherwise see nothing paused and open the microphone again, skipping the wait (T-340).
            paused = true
            handler.removeCallbacks(openFailed)
            handler.post(openFailed)
        }
    }

    /** The capture ended by itself (on its thread): the microphone is already back. A report from a capture already replaced changes nothing. */
    private fun stopped(capture: WakeCapture) {
        handler.post {
            if (destroyed || !listener.captureStopped(capture)) return@post
            backOff(ran = true, "wake listening stopped by itself")
        }
    }

    /**
     * Show "Paused" and try again after a wait that grows (2 s, 10 s, 30 s, then every 2 minutes), so a microphone that
     * keeps failing isn't hammered. A capture that [ran] for a while before failing starts the waits over.
     */
    private fun backOff(ran: Boolean, why: String) {
        if (stopping || destroyed) return
        if (ran && android.os.SystemClock.elapsedRealtime() - listeningSince > STABLE_MS) failures = 0
        val wait = RETRY_MS[minOf(failures, RETRY_MS.lastIndex)]
        failures++
        // This end is counted here; the refresh below must not take it for a healthy run's end and forgive it.
        sawListening = false
        Log.w(TAG, "$why; trying again in ${wait / 1000} s")
        paused = true
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, wait)
        refresh()
    }

    /** A call asked for by a wake phrase that never showed up as running (abandoned too fast to see): listen again. */
    private fun settleWake() {
        if (!callActive) listener.abandonWake()
        refresh()
    }

    /** A wake phrase was heard (on the capture's thread), by [capture]: the listener ignores one it has already closed. */
    private fun heard(capture: WakeCapture, target: WakeTarget) = listener.heard(capture, target)

    private fun startCall(target: WakeTarget): Boolean = try {
        // The phrase says which bot; it says nothing else, and is never logged.
        Log.i(TAG, "wake-hit n=${wakes.incrementAndGet()}")
        CallService.start(this, target.botId, target.botName, source = Source.WakePhrase)
        handler.removeCallbacks(settle)
        handler.postDelayed(settle, SETTLE_MS)
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "a wake phrase was heard but the call could not start: ${e.message}")
        false
    }

    private fun stop() {
        standDown()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    /**
     * What [stop] and a refused start share: nothing listens from here, the plain notification is posted, and a start
     * before onDestroy() begins again from scratch (T-293 part 3: a refused start used to leave the listener and its
     * retry as they were).
     */
    private fun standDown() {
        // A swipe between stopSelf() and onDestroy() must not re-show "Listening".
        stopping = true
        if (running === this) running = null
        listener.shutDown()
        sawListening = false
        // A start before onDestroy() begins again from scratch: no retry left waiting, nothing paused.
        handler.removeCallbacks(retry)
        handler.removeCallbacks(settle)
        handler.removeCallbacks(openFailed)
        paused = false
        failures = 0
        // What QuickStart.post shows; a start before onDestroy() then shows it too, not the old "Listening" (Opus (e)).
        statusShown = "Ready"
        QuickStart.post(this)
    }

    private fun showStatus(status: String) {
        if (status == statusShown) return
        statusShown = status
        getSystemService(NotificationManager::class.java).notify(QuickStart.NOTIFICATION_ID, notification(status))
    }

    private fun notification(status: String): Notification = QuickStart.notification(this, status)

    /** The notification was swiped away: post what it showed again. */
    fun repost() {
        reposts.incrementAndGet()
        getSystemService(NotificationManager::class.java).notify(QuickStart.NOTIFICATION_ID, notification(statusShown.ifEmpty { "Ready" }))
    }

    /** False when Android refuses a microphone service from here; the service then stops and a plain notification stays. */
    private fun goForeground(status: String): Boolean = try {
        startForeground(QuickStart.NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        statusShown = status
        true
    } catch (e: SecurityException) {
        refused(e)
    } catch (e: IllegalStateException) {
        refused(e)
    }

    private fun refused(e: Exception): Boolean {
        Log.w(TAG, "Android would not start the microphone service from here: ${e.message}")
        standDown()
        // As stop(): a service already in the foreground leaves the plain notification standDown() posted (#29, Sonnet).
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
        return false
    }

    companion object {
        private const val TAG = "RadioWake"

        /** What the notification says while the microphone is open for wake phrases. */
        internal const val LISTENING = "Listening for wake phrases"

        /** How many times a swipe brought the notification back, in this process: for the debug probe (T-293). */
        internal val reposts = AtomicInteger()

        /** The service that is running, for the delete intent of its notification to reach. Main thread only. */
        @Volatile
        internal var running: WakeService? = null

        /** Loads the keyword bundle; a test stands in for it (no native model under Robolectric). */
        @VisibleForTesting
        internal var loadSpotter: (File, (Throwable) -> Unit) -> LoadedSpotter? = { dir, onFailure -> WakeSpotter.load(dir, onFailure) }

        /** Opens the microphone for the spotter; a test stands in for it (no AudioRecord under Robolectric). */
        @VisibleForTesting
        internal var openMic: (MicCapture.Spotting, (WakeCapture, WakeTarget) -> Unit, (WakeCapture) -> Unit) -> WakeCapture? =
            { spotter, onHit, onStopped -> MicCapture.open(spotter, onHit, onStopped) }
        // shortcut: fixed back-off steps; upgrade when a phone log shows they are wrong.
        private val RETRY_MS = longArrayOf(2_000, 10_000, 30_000, 120_000)

        /** A capture that lasted this long was healthy: the next failure starts the back-off over. */
        private const val STABLE_MS = 60_000L

        /** How long a call started by a wake phrase has to show up as running before the listener hears again. */
        private const val SETTLE_MS = 30_000L
    }
}

/** Starts and stops [WakeService] to match the Feel switch (T-220). */
object WakeStarter {
    /**
     * Whether a Feel edit should ask for the microphone: one made with the wake-phrase control, turning listening on
     * while Radio may not use the microphone. Any other edit (Push-to-talk, the pause) asks nothing (CodeRabbit, PR #8).
     */
    fun asksForMic(before: WakeListening, after: WakeListening, micAllowed: Boolean): Boolean =
        !micAllowed && after != WakeListening.Off && after != before

    /**
     * Bring the service in line with the switch. Call it while Radio is in front (the app starting, the
     * switch changing): Android refuses to start a microphone service from the background. Anywhere else,
     * only the plain quick-start notification is put back.
     */
    fun sync(context: Context, inFront: Boolean) {
        val app = context.applicationContext
        val wanted = FeelStore.get(app).current.wakeListening != WakeListening.Off &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            QuickStart.blockedReason(app) == null
        val intent = Intent(app, WakeService::class.java)
        if (!wanted) {
            app.stopService(intent)
            QuickStart.post(app)
            return
        }
        if (!inFront) {
            QuickStart.post(app)
            return
        }
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: RuntimeException) {
            Log.w("RadioWake", "could not start the wake service: ${e.message}")
            QuickStart.post(app)
        }
    }
}
