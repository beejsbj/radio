package dev.burooj.cockpitradio.calling

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.burooj.cockpitradio.BuildConfig
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.cues.CueCatalog
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.push.BotFaces
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import dev.burooj.cockpitradio.voice.OwnVoiceStore
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.FileInput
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
import kotlinx.coroutines.flow.combine
import java.io.File
import java.lang.ref.WeakReference

/**
 * Keeps a call alive while the screen is off and the phone is locked (spec: System integration).
 *
 * A foreground service of type phone call, microphone and media playback, showing Android's
 * ongoing-call notification ([CallNotification]): who the call is with, Hang up, and the status-bar
 * chip. While the call is open its audio is a call's ([CallAudio]) and a headset's button hangs up
 * ([CallButtons]) (T-273). It owns the one [CallRuntime] there is; the call screen reads it from [Calls].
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
 * `--ez proof_feedback true` such a call still sends its Feel feedback (T-214's marker proof); with
 * `--ez proof_skip_own_voice true` it runs without the own-voice gate, which hears a synthetic voice as someone
 * else's (T-347). Only a shell reaches these: the debug manifest exports this service behind DUMP, and no other way
 * in passes them on.
 */
class CallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var starting = false
    private var startJob: Job? = null
    private var waitingShortcut: ResultReceiver? = null
    /** Keeps the notification on the bot the running call is with (T-253). */
    private var follow: NotificationFollow<Notification>? = null
    /** Who the call being started is with, for the notification while there is no call yet. */
    private var startingName: String? = null
    private var startingBotId: String? = null

    // The running call's audio and headset button, and whether a phone call holds it (T-273). Main thread.
    private var audio: CallAudio? = null
    /** The call's registration, for as long as Telecom owns its audio. The runtime reads it off the main thread. */
    @Volatile private var telecom: CallRegistration? = null
    private var phoneWatch: AutoCloseable? = null
    private var running: CallRuntime? = null
    private var buttons: CallButtons? = null
    private var held = false
    /** When the call began, for the notification's timer. */
    private var startedAt = System.currentTimeMillis()
    /** The face on the notification, decoded once per bot rather than at every post (PR #55 review). */
    private var face: Bitmap? = null
    private var faceOf: String? = null
    /** Debug proofs: keeps the CPU awake for a file input (see [begin]). */
    private var proofWake: PowerManager.WakeLock? = null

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
                skipOwnVoice = BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_PROOF_SKIP_OWN_VOICE, false),
                proofReply = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_PROOF_REPLY)?.take(PROOF_REPLY_MAX_CHARS) else null,
                startedLocked = phoneLocked(this),
                shortcut = IntentCompat.getParcelableExtra(intent, EXTRA_SHORTCUT, ResultReceiver::class.java),
            )
            ACTION_TALK -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                // No call yet but a start still looking up the voice: Talk has nothing to do, and
                // must not stop the start it arrived in the middle of. Only End does that.
                if (call != null) call.talk(intent.getLongExtra(EXTRA_PRESSED_AT, SystemClock.elapsedRealtime()))
                else if (!starting) stopNow()
            }
            ACTION_END -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                endCall()
            }
            ACTION_DEBUG_CUE, ACTION_DEBUG_SETTING -> {
                goForeground(call?.state?.value?.botName ?: "your bot")
                debug(intent, call)
            }
            else -> {
                goForeground(call?.state?.value?.botName ?: startingName ?: "your bot")
                if (call == null && !starting) stopNow()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Debug builds only, for the cue proofs (T-219; this service is exported only in debug, behind
     * the shell's DUMP permission):
     *  - `-a ...DEBUG_CUE --es event heard_you|working|done|switching|needs_yes_or_no|switched_to_direct|no_signal
     *    [--es to rose --es toname Rose]`: fire that event into the running call and play its cue;
     *  - `-a ...DEBUG_SETTING [--ez cues false] [--es cue_voice af_heart|default]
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
        callOver()
        scope.cancel()
        clearStarting()
        Calls.current.value?.end()
        super.onDestroy()
    }

    private fun dismissShortcut() {
        waitingShortcut?.send(0, null)
        waitingShortcut = null
    }

    private fun clearStarting() {
        dismissShortcut()
        starting = false
        Calls.startAbandoned()
    }

    private fun refuseDuringUpdate(message: String = "Radio is updating. Try calling again when it finishes.") {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopNow()
    }

    private fun stopNow() {
        // An End that comes while the call is still looking up its bot's voice stops that start too,
        // so no call begins in a service that is already stopping.
        startJob?.cancel()
        callOver()
        clearStarting()
        startingName = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * [voice] is the bot's voice for [engine], when the app already holds the bot list (the call
     * button does), so the call needn't wait for the bot list. Without it (an adb or proof start) the bot list is
     * asked for it first, for at most [VOICE_LOOKUP_TIMEOUT_MS].
     */
    private fun start(botId: String, name: String?, engine: VoiceEngine, voice: String?, handsFree: Boolean, proofAudio: String?,
                      proofFeedback: Boolean = false, proofReply: String? = null, skipOwnVoice: Boolean = false,
                      startedLocked: Boolean = true, shortcut: ResultReceiver? = null) {
        // A second start mid-call (or while the first is still looking up the bot's voice) keeps
        // the running call's notification.
        Calls.current.value?.let { running ->
            goForeground(running.state.value.botName)
            shortcut?.send(0, null)
            return
        }
        val botName = name ?: botId.replaceFirstChar { it.uppercase() }
        if (!starting) {
            // The previous runtime retired on its worker, but its cleanup can still be queued
            // behind this start. Retire its listeners before attaching this call's audio.
            if (follow != null) callOver()
            // Before the first notification, so it has the bot's face and the timer starts now (PR #55 review).
            startingBotId = botId
            startedAt = System.currentTimeMillis()
        }
        val phoneForeground = goForeground(botName)
        if (starting) {
            shortcut?.send(0, null)
            return
        }
        waitingShortcut = shortcut
        if (!Calls.startAccepted()) return refuseDuringUpdate()
        starting = true
        startingName = botName
        // A call to Android from the moment it starts, before the voice lookup (T-273).
        val registrar = telecomRegistrar(applicationContext)?.takeIf { telecomCanTake(phoneForeground) }
        if (registrar == null) startCallAudio()
        buttons = CallButtons(this, ::endCall)
        val vault = DeviceKeyVault(applicationContext)
        // Debug proofs only: files in the app's own private files, never anything else.
        val proofFiles = proofAudio?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }?.let { dir ->
            File(filesDir, dir).listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name }.orEmpty()
        }
        val proof = Proof.of(BuildConfig.DEBUG, proofFiles, handsFree, proofFeedback, skipOwnVoice, startedLocked, reply = proofReply)
        // Every use is logged: a call that runs without the own-voice gate takes anyone's voice as Burooj's.
        if (proof.skipsOwnVoice) Log.w(TAG, "own-voice gate skipped for this proof_audio call (debug build, ${proofFiles?.size ?: 0} files)")
        startJob = scope.launch {
            try {
                // A cancelled wait or a process restart can outlive the in-memory hold. Check Android
                // off the main thread before beginning a call. An uncommitted copy can still yield to us.
                val replacing = withContext(Dispatchers.IO) {
                    try {
                        packageManager.packageInstaller.mySessions.any { it.isSealed && it.appPackageName == packageName }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null // Android couldn't tell us whether it is safe to start a call.
                    }
                }
                if (replacing == null) return@launch refuseDuringUpdate("Radio couldn't check whether it's updating. Try calling again.")
                if (replacing) return@launch refuseDuringUpdate()
                dismissShortcut()
                // Never surface a start that lost the install race on a watch or car.
                if (registrar != null) startTelecom(registrar, botName)
                // Burooj's voice print is a file: read off the main thread (PR #45 round 2, Hydrogen 7).
                val (pairing, print) = withContext(Dispatchers.IO) {
                    vault.pairingId() to OwnVoiceStore.of(applicationContext).usable()
                }
                val backend = HermesBackend(
                    BuildConfig.BACKEND_URL, deviceKey = vault::key,
                    transcriptKey = pairedTranscriptKey(pairing, vault::pairingId, vault::key),
                )
                val spoken = voice ?: withContext(Dispatchers.IO) { voiceLookup(backend, botId, engine) }
                // Don't start capture while Telecom is still dialing or deciding on admission.
                telecom?.awaitAudio()
                begin(backend, botId, botName, spoken, engine, proof, print, pairing)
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

    /**
     * How a call starts: hands-free or not, whether the phone was locked (T-218), and, for the debug proofs, the audio to
     * play (T-213) or the reply the bot gives (T-217). [skipsOwnVoice] (T-347): the own-voice gate hears a synthetic proof voice as someone else's, so a proof
     * call may run without it. Only a debug build's call that plays [files] in place of the microphone; a call on the
     * real microphone keeps the gate whatever its intent asked.
     */
    internal class Proof private constructor(
        val handsFree: Boolean,
        val files: List<File>?,
        val feedback: Boolean,
        val reply: String?,
        val startedLocked: Boolean,
        val skipsOwnVoice: Boolean,
    ) {
        /** The voice print the call's gate runs with: none when [skipsOwnVoice]. */
        fun ownVoice(print: OwnVoiceProfile?): OwnVoiceProfile? = print.takeUnless { skipsOwnVoice }

        /**
         * A call that plays [files], or whose bot's reply is the proof's own [reply], is a dry run: its turns are timed
         * and logged, never sent to a bot. This is what makes [skipsOwnVoice] safe on the phone, which runs a debug
         * build day to day: a call without the gate hears only the files, and nothing it hears reaches a bot.
         */
        val dryRun: Boolean get() = files != null || reply != null

        companion object {
            fun of(debug: Boolean, files: List<File>?, handsFree: Boolean, feedback: Boolean, skipOwnVoiceAsked: Boolean, startedLocked: Boolean,
                   reply: String? = null) =
                Proof(
                    handsFree = handsFree || files != null,
                    files = files,
                    feedback = feedback,
                    reply = reply,
                    startedLocked = startedLocked,
                    skipsOwnVoice = debug && files != null && skipOwnVoiceAsked,
                )
        }
    }

    private fun begin(backend: HermesBackend, botId: String, botName: String, voice: String, engine: VoiceEngine, proof: Proof,
                      ownVoice: OwnVoiceProfile?, pairing: String?) {
        val proofFiles = proof.files
        // A file input has no microphone to keep the CPU awake while the screen is off.
        proofWake = proofFiles?.let {
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cockpitradio:turn-proof")
                .apply { acquire(30 * 60 * 1000L) }
        }
        lateinit var runtime: CallRuntime
        lateinit var follower: NotificationFollow<Notification>
        runtime = CallRuntime(
            applicationContext,
            backend,
            CallBot(botId, botName, voice),
            // This call's own follower, not whichever the service holds when it ends (PR #48 re-check).
            onEnded = whenEnded({ follower }) { runtime.endedCall },
            engine,
            settings = FeelStore.get(this).current.callSettings().copy(handsFree = proof.handsFree),
            input = proofFiles?.let { files -> { clock, endCall -> FileInput(files, clock, onDone = endCall) } },
            // shortcut: these two arguments are tested apart (ProofOwnVoiceTest, CardAnswersTest), not as one call:
            // nothing runs begin() to show that a call without the own-voice gate is always a dry run, which keeps
            // what the file input hears from a bot. Upgrade to a test of a whole file-input call when a CallRuntime
            // harness exists.
            dryRun = proof.dryRun,
            feedbackInDryRun = proof.feedback,
            feedback = dev.burooj.cockpitradio.RadioGraph.get(applicationContext).feedback,
            feedbackPairing = pairing,
            proofReply = proof.reply,
            ownVoice = proof.ownVoice(ownVoice),
            // Live or direct (T-225): the Feel page's choice, direct by default.
            modeChoice = FeelStore.get(this).current.mode,
            // With call audio set up, its one listener owns both edges of a phone hold.
            hasCallAudio = audio != null || telecom != null,
            telecomOwnsAudio = { telecom != null },
            startedLocked = proof.startedLocked,
        )
        running = runtime
        Calls.started(runtime)
        // A switch moves the call to another bot (the call screen follows); the notification does too.
        // Posted again under the same id, so the foreground service and its types are left alone.
        // Built outside the follower's lock (it reads the face); only the post is under it.
        follower = NotificationFollow(scope, runtime.state.map { it.botName }, ::notification, ::postNotification)
        follow = follower
        clearStarting()
        startingName = null
        // Close the startup race with prepare(). The runtime replays the hold after CallStarted.
        if (held) runtime.holdBegan()
        startRuntime(runtime)
    }

    private fun endCall() {
        // Close the callback window now, even if the runtime's serial queue hasn't reached End.
        telecom?.close()
        Calls.current.value?.end() ?: stopNow()
    }

    /** Only an opt-in build has a registrar to ask about (T-277). */
    private fun telecomCanTake(phoneForeground: Boolean): Boolean {
        val reason = when {
            !phoneForeground -> "no phone-call foreground type"
            // Telecom would put that call on hold to make Radio's active. The ordinary path waits for it.
            callAudioDevices(this).mode in CallAudio.PHONE_MODES -> "a phone call is under way"
            else -> return true
        }
        Log.i(TAG, "telecom: not tried ($reason); using ordinary call audio")
        return false
    }

    private fun startTelecom(registrar: CallRegistrar, name: String) {
        val devices = callAudioDevices(this)
        lateinit var attempt: CallRegistration
        attempt = registrar.prepare(object : CallRegistration.Owner {
            override fun current() = telecom === attempt &&
                (starting || (running != null && Calls.current.value === running))

            override fun repost() = this@CallService.repost()

            override fun hold(held: Boolean) {
                // Only release a hold we took. System microphone mute remains Android's own.
                if (held && running?.phoneHeld == true) return
                if (!held && !this@CallService.held) return
                changeHold(held)
                leaveForPhoneCall(devices)
            }

            override fun end() = endCall()

            override fun fallback() {
                telecom = null
                phoneWatch?.close()
                phoneWatch = null
                // T-273 decides from Android's mode now whether a phone call still has the audio.
                val wasHeld = held
                held = false
                startCallAudio()
                if (wasHeld && !held) changeHold(false)
            }
        })
        telecom = attempt
        // Android's mode events are posts: one can arrive after its watcher closed.
        phoneWatch = devices.watchMode { if (telecom === attempt) leaveForPhoneCall(devices) }
        attempt.start(name)
    }

    /**
     * Telecom never resumes a call that a phone call put on hold, and doesn't say that the phone call ended: it
     * even keeps the phone call's mode while Radio's call is on hold. So Radio leaves Telecom once a phone call has
     * the audio, and T-273 resumes it when that ends. A hold for anything else (another app's call, a headset, a
     * car) stays with Telecom, which alone knows when it is over.
     */
    private fun leaveForPhoneCall(devices: CallAudioDevices) {
        if (held && devices.mode == AudioManager.MODE_IN_CALL) telecom?.release()
    }

    private fun changeHold(phoneCall: Boolean) {
        if (running != null && Calls.current.value !== running) return
        held = phoneCall
        Log.i(TAG, when {
            telecom != null -> if (phoneCall) "telecom: on hold" else "telecom: back from hold"
            else -> if (phoneCall) "held for a phone call" else "back from the phone call"
        })
        // Close capture before doing any notification work, even if Android refuses the update.
        if (phoneCall) running?.holdBegan() else afterPhoneCall()
        repost()
    }

    /** T-273 is the sole routing owner when Telecom is disabled, unsupported or refused. */
    private fun startCallAudio() {
        val callAudio = CallAudio(callAudioDevices(this), ::changeHold)
        audio = callAudio
        try {
            callAudio.start()
        } catch (e: RuntimeException) {
            Log.w(TAG, "the call's audio couldn't be set up; the call goes on without it", e)
            audio = null
        }
    }

    /**
     * The notification again, after a hold or its end (T-273): through the running call's follower, so it
     * is never posted after the call's end has closed it (PR #48 re-check); while the call is still starting,
     * directly. Main thread.
     */
    private fun repost() {
        val name = Calls.current.value?.state?.value?.botName ?: startingName ?: return
        follow?.repost(name) ?: postNotification(notification(name))
    }

    private fun postNotification(built: Notification) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, built)
        } catch (e: RuntimeException) {
            if (e !is SecurityException && e !is IllegalArgumentException && e !is IllegalStateException) throw e
            Log.w(TAG, "Android refused the ongoing call notification update")
        }
    }

    /**
     * What a call's runtime calls when it has ended, on its own queue: the last call becomes [ended]'s,
     * and the rest is the main thread's ([callEnded]), as the audio, the button and the notification are.
     */
    @VisibleForTesting
    internal fun whenEnded(follower: () -> NotificationFollow<*>? = { null }, ended: () -> EndedCall?): () -> Unit = {
        Calls.ended(ended())
        val ending = follower()
        Handler(mainLooper).post { callEnded(ending) }
    }

    /**
     * The call has ended, on the main thread: give the audio back first, so nothing it reports later can post
     * the call notification; close the call's [follower], waiting for a post in flight; then take the
     * notification down and stop. Not if another call has started meanwhile: that one owns the service now.
     */
    @VisibleForTesting
    internal fun callEnded(follower: NotificationFollow<*>? = null) {
        // A replacement owns the service even while it is still looking up its voice.
        if (follow !== follower || Calls.isActive) return
        callOver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Retire this call's resources without stopping the service. Main thread, safe to repeat. */
    private fun callOver() {
        proofWake?.takeIf { it.isHeld }?.release()
        proofWake = null
        telecom?.close()
        telecom = null
        phoneWatch?.close()
        phoneWatch = null
        running = null
        audio?.stop()
        audio = null
        buttons?.close()
        buttons = null
        held = false
        follow?.end { }
        follow = null
    }

    /**
     * Foreground as a phone call (T-273), with microphone and media playback when Android allows the
     * microphone (Radio is in front and has RECORD_AUDIO), else without the microphone, which still
     * keeps the call and its spoken replies alive. A later press of Talk, made in front, upgrades it.
     * If Android refuses the phone-call type, the call carries on as before it existed.
     */
    private fun goForeground(botName: String): Boolean {
        val notification = notification(botName)
        val canRecord = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or playback
        val call = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        val tries = (if (canRecord) listOf(mic or call, mic) else emptyList()) + listOf(playback or call, playback)
        for ((i, types) in tries.withIndex()) {
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                return types and call != 0
            } catch (e: RuntimeException) {
                // SecurityException, or IllegalStateException (ForegroundServiceStartNotAllowedException).
                if (e !is SecurityException && e !is IllegalStateException || i == tries.lastIndex) throw e
                Log.i(TAG, "foreground types $types not allowed from here; trying fewer (${e.message})")
            }
        }
        return false
    }

    /** The ongoing-call notification for [botName], with its face: the bot the running call is with, or the one it is starting with. */
    private fun notification(botName: String): Notification {
        val botId = Calls.current.value?.state?.value?.botId ?: startingBotId
        if (botId != faceOf) {
            // A cached picture, or the bot's initial: read once per bot.
            face = botId?.let { BotFaces(this).face(it, null, size = 128) }
            faceOf = botId
        }
        return CallNotification.build(this, botName, face, held, startedAt)
    }

    companion object {
        /**
         * Whether the phone is locked as a call starts (T-218, T-293 gap 7): the keyguard shows (a wake phrase in the
         * pocket, the side key or the lock-screen button over it), the device still needs its PIN, or the screen is dark
         * (a wake phrase in the pocket before the keyguard is up). Such a call reads approvals and questions out but
         * never answers one. Unknown counts as locked.
         */
        fun phoneLocked(context: Context): Boolean = try {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            keyguard == null || power == null || keyguard.isKeyguardLocked || keyguard.isDeviceLocked || !power.isInteractive
        } catch (e: RuntimeException) {
            true
        }

        const val ACTION_START = "dev.burooj.cockpitradio.action.START_CALL"
        const val ACTION_TALK = "dev.burooj.cockpitradio.action.TALK"
        const val ACTION_END = "dev.burooj.cockpitradio.action.END_CALL"
        private const val EXTRA_PRESSED_AT = "pressed_at"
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
        const val EXTRA_HANDS_FREE = "hands_free"
        const val EXTRA_PROOF_AUDIO = "proof_audio"

        /** Which way in started the call (T-220): a [Source] id. For the log; it changes nothing. */
        const val EXTRA_SOURCE = "source"

        /** The bot a call opens with when the way in names none (the tile, the side key): Otto, the default bot. */
        const val DEFAULT_BOT = "otto"

        /**
         * Debug proofs: `--es proof_reply TEXT` makes the call a dry run whose bot answers every turn with TEXT, a
         * second later, spoken on the phone: a reply to talk over with no bot run (T-217's barge-in proofs). Nothing
         * is billed only with the judge chain off: a dry run still asks the call's judge who a line was for (with a
         * voice enrolled, or when a line names another bot), and with the chain on that goes to the plugin's paid provider (T-355). The microphone is
         * the input unless `proof_audio` is given too.
         */
        const val EXTRA_PROOF_REPLY = "proof_reply"
        private const val PROOF_REPLY_MAX_CHARS = 2_000

        /** Debug proofs: `--ez proof_feedback true` sends a proof call's Feel feedback to the intake (T-214). */
        const val EXTRA_PROOF_FEEDBACK = "proof_feedback"

        /**
         * Debug proofs (T-347): `--ez proof_skip_own_voice true` on a `proof_audio` call runs it without the own-voice
         * gate, which hears the synthetic voice as someone else's. Ignored on any other call, and in a release build.
         */
        const val EXTRA_PROOF_SKIP_OWN_VOICE = "proof_skip_own_voice"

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

        @VisibleForTesting
        internal var telecomRegistrar: (Context) -> CallRegistrar? = ::platformTelecom

        /** The phone's audio as a call sees it; a test swaps in one it can read (PR #55 review). */
        @VisibleForTesting
        internal var callAudioDevices: (Context) -> CallAudioDevices = ::PlatformCallAudio

        /** Starts a call's runtime; a test swaps it for nothing, so a call can begin without its voice models. */
        @VisibleForTesting
        internal var startRuntime: (CallRuntime) -> Unit = { it.start() }

        /** What a call does when the phone call that held it ends; a test swaps it to count. */
        @VisibleForTesting
        internal var afterPhoneCall: () -> Unit = { Calls.current.value?.resumeAfterHold() }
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

        /** The call button's intent: [bot]'s voice for [engine], the one the call speaks with, so no lookup is needed. */
        internal fun startIntentFor(context: Context, bot: Bot, engine: VoiceEngine): Intent =
            startIntent(context, bot.id, bot.name, engine.voiceFor(bot), engine)

        /** Start a call with [bot] in [engine]'s voice for it, from the call button. */
        fun start(context: Context, bot: Bot, engine: VoiceEngine) = send(context, startIntentFor(context, bot, engine))

        fun start(context: Context, botId: String, botName: String, voice: String? = null, engine: VoiceEngine? = null, source: Source? = null) =
            send(context, startIntent(context, botId, botName, voice, engine, source))

        private const val EXTRA_SHORTCUT = "shortcut"

        /**
         * A text toast from a background service can disappear when notifications are off. In
         * that case keep the transparent entry in front until the service has checked the install
         * and posted any refusal. Use a fresh intent, never the extras passed to the assistant.
         */
        internal fun startFromShortcut(activity: Activity, source: Source) {
            val intent = startIntent(activity, DEFAULT_BOT, "Otto", null, source = source)
            if (activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                send(activity, intent)
                activity.finish()
                return
            }
            val main = Handler(activity.mainLooper)
            val entry = WeakReference(activity)
            fun dismiss(slow: Boolean) {
                val screen = entry.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return
                if (slow) Toast.makeText(screen, "Call start not confirmed. Check Radio before trying again.", Toast.LENGTH_LONG).show()
                screen.finish()
            }
            val timeout = Runnable { dismiss(slow = true) }
            intent.putExtra(EXTRA_SHORTCUT, object : ResultReceiver(main) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    main.removeCallbacks(timeout)
                    dismiss(slow = false)
                }
            })
            // Do not leave an invisible activity on top if Android never delivers the start.
            main.postDelayed(timeout, 5_000)
            send(activity, intent)
        }

        fun talk(context: Context, pressedAt: Long = SystemClock.elapsedRealtime()) =
            send(context, Intent(context, CallService::class.java).setAction(ACTION_TALK).putExtra(EXTRA_PRESSED_AT, pressedAt))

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

    /** [active], read now. */
    val isActive: Boolean get() = _current.value != null || _starting.value

    // The updater and every call entry point make their final decision under the same lock.
    // Only the decision is locked, never Android's install or a call. Count each attempt so an
    // old installer unwinding after Cancel cannot clear the hold belonging to a retry.
    private var installs = 0

    @Synchronized internal fun reserveInstall(): Boolean {
        if (isActive) return false
        installs++
        return true
    }

    @Synchronized internal fun releaseInstall() {
        check(installs > 0) { "No install to release" }
        installs--
    }

    @Synchronized internal fun startAccepted(): Boolean {
        if (installs > 0) return false
        _starting.value = true
        return true
    }

    internal fun startAbandoned() {
        _starting.value = false
    }

    private val _lastEnded = MutableStateFlow<EndedCall?>(null)
    val lastEnded: StateFlow<EndedCall?> = _lastEnded.asStateFlow()

    @Synchronized internal fun started(runtime: CallRuntime) {
        _lastEnded.value = null
        _current.value = runtime
        _starting.value = false
    }

    internal fun ended(call: EndedCall? = null) {
        _lastEnded.value = call
        _current.value = null
    }

    /** Burooj tapped how [call] felt, or passed: don't ask about it again. */
    fun feltAnswered(call: EndedCall): Boolean = _lastEnded.compareAndSet(call, null)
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
internal class NotificationFollow<T>(
    scope: CoroutineScope,
    names: Flow<String>,
    /** Makes what [post] shows, outside the lock (it may read a file). */
    private val prepare: (String) -> T,
    private val post: (T) -> Unit,
) {
    private val lock = Any()
    private var open = true
    private val job = scope.followCallBot(names) { name -> show(name) }

    /** Show [name] again, as a switch would, unless [end] has closed the follower (T-273: a hold). */
    fun repost(name: String) = show(name)

    private fun show(name: String) {
        val built = prepare(name)
        synchronized(lock) { if (open) post(built) }
    }

    fun end(stop: () -> Unit) {
        synchronized(lock) { open = false }
        job.cancel()
        stop()
    }
}

/** A follower that posts the name itself (the tests' shape). */
internal fun NotificationFollow(scope: CoroutineScope, names: Flow<String>, post: (String) -> Unit): NotificationFollow<String> =
    NotificationFollow(scope, names, { it }, post)
