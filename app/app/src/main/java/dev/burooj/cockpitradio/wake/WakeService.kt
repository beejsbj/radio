package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.calling.Source
import dev.burooj.cockpitradio.call.ListeningInputs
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
    private var spotter: WakeSpotter? = null
    private var spotterLoaded = false
    private var callActive = false
    private var observing = false
    private var statusShown = ""
    private var listeningSince = 0L
    private var wakes = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // The only place a capture is opened from: the listener's, when the policy says so.
        listener = WakeListener(::openCapture, ::startCall)
        headsets = HeadsetWatcher(this, ::refresh)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground("Starting")) return START_NOT_STICKY
        if (!observing) {
            observing = true
            headsets.start()
            FeelStore.get(this).settings.onEach { refresh() }.launchIn(scope)
            Calls.active.onEach { active -> callActive = active; refresh() }.launchIn(scope)
            // The bundle is a few MB of model: load it off the main thread, then listen if the policy says so.
            scope.launch {
                spotter = withContext(Dispatchers.IO) { WakeSpotter.load(filesDir) }
                spotterLoaded = true
                if (spotter == null) Log.w(TAG, "wake phrases off: no keyword bundle with wake phrases on the phone")
                refresh()
            }
        }
        refresh()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (observing) headsets.stop()
        listener.shutDown()
        spotter?.let { runCatching { it.close() } }
        scope.cancel()
        super.onDestroy()
    }

    /** Re-read the phone's state and tell the listener; stop the service when there is nothing left to wait for. */
    private fun refresh() {
        val setting = FeelStore.get(this).current.wakeListening
        val micAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (setting == WakeListening.Off || !micAllowed) {
            stop()
            return
        }
        val wasListening = listener.listening
        listener.update(
            ListeningInputs(
                setting = setting,
                headsetOrCar = headsets.connected(),
                // Without the bundle there is nothing to hear with, so the microphone stays shut.
                micAllowed = micAllowed && spotterLoaded && spotter != null,
                callRunning = callActive,
            ),
        )
        val listening = listener.listening
        if (listening && !wasListening) listeningSince = android.os.SystemClock.elapsedRealtime()
        if (!listening && wasListening) {
            // Numbers only, for the false-wake and battery proofs (docs/proof/T-220): never what was said.
            Log.i(TAG, "wake-listening-stopped listenedS=${(android.os.SystemClock.elapsedRealtime() - listeningSince) / 1000} wakes=$wakes")
        }
        showStatus(if (listening) "Listening for wake phrases" else "Ready")
    }

    private fun openCapture(): WakeCapture? {
        val spotter = spotter ?: return null
        return MicCapture.open(spotter, ::heard)
    }

    /** A wake phrase was heard (on the capture's thread). */
    private fun heard(target: WakeTarget) = listener.heard(target)

    private fun startCall(target: WakeTarget): Boolean = try {
        wakes++
        // The phrase says which bot; it says nothing else, and is never logged.
        Log.i(TAG, "wake-hit n=$wakes")
        CallService.start(this, target.botId, target.botName, source = Source.WakePhrase)
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "a wake phrase was heard but the call could not start: ${e.message}")
        false
    }

    private fun stop() {
        listener.shutDown()
        QuickStart.post(this)
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun showStatus(status: String) {
        if (status == statusShown) return
        statusShown = status
        getSystemService(NotificationManager::class.java).notify(QuickStart.NOTIFICATION_ID, notification(status))
    }

    private fun notification(status: String): Notification = QuickStart.notification(this, status)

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
        QuickStart.post(this)
        stopSelf()
        return false
    }

    companion object {
        private const val TAG = "RadioWake"
    }
}

/** Starts and stops [WakeService] to match the Feel switch (T-220). */
object WakeStarter {
    /**
     * Bring the service in line with the switch. Call it while Radio is in front (the app starting, the
     * switch changing): Android refuses to start a microphone service from the background. Anywhere else,
     * only the plain quick-start notification is put back.
     */
    fun sync(context: Context, inFront: Boolean) {
        val app = context.applicationContext
        val wanted = FeelStore.get(app).current.wakeListening != WakeListening.Off &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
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
