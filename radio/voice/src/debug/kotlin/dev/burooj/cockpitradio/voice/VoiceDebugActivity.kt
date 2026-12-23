package dev.burooj.cockpitradio.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import dagger.hilt.EntryPoints
import dev.burooj.cockpitradio.contract.VoiceInEvent
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug-only in-memory coordinator for testing `VoiceIn` + `VoiceOut` with a fake reply engine.
 * Never logs spoken words to logcat; writes an optional local JSON report only when requested by
 * the debug harness (`write_report = true`) so the proof script can read and immediately delete it.
 */
internal object VoiceDebugHarness {
    private const val TAG = "RadioVoiceDebug"
    private const val REPORT_FILE = "debug_voice_last.json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var outCollectJob: Job? = null
    private val replyIds = AtomicInteger(0)

    @Volatile
    var statusText: String = "Idle"
        private set

    var onStatus: ((String) -> Unit)? = null

    private fun setStatus(text: String) {
        statusText = text
        onStatus?.invoke(text)
    }

    fun startDownload(
        context: Context,
        allowMetered: Boolean,
    ) {
        val app = context.applicationContext
        val store = EntryPoints.get(app, VoiceParts::class.java).modelStore()
        activeJob?.cancel()
        setStatus("Downloading models...")
        activeJob =
            scope.launch {
                val progressJob =
                    launch {
                        store.percent.collect { p ->
                            setStatus("Downloading models: $p%")
                        }
                    }
                try {
                    val dir = store.fetch(app, allowMetered = allowMetered).await()
                    val sizeBytes =
                        File(dir).walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    Log.i(TAG, "models ready bytes=$sizeBytes")
                    writeStatusReport(app, "ready", JSONObject().put("bytes", sizeBytes))
                    setStatus("Models ready (${sizeBytes / 1_000_000} MB)")
                } catch (e: Exception) {
                    Log.w(TAG, "models failed: ${e.javaClass.simpleName}")
                    writeStatusReport(app, "failed", JSONObject().put("error", e.javaClass.simpleName))
                    setStatus("Models failed: ${e.javaClass.simpleName}")
                } finally {
                    progressJob.cancel()
                }
            }
    }

    fun startRoundTrip(
        context: Context,
        writeReport: Boolean,
        useVoiceComm: Boolean,
        replyMode: String,
    ) {
        val app = context.applicationContext
        val parts = EntryPoints.get(app, VoiceParts::class.java)
        val voiceIn = parts.voiceIn()
        val voiceOut = parts.voiceOut()

        MicCapture.useVoiceCommunication = useVoiceComm
        val previousJob = activeJob
        activeJob = null
        outCollectJob?.cancel()
        outCollectJob = null

        val turns = JSONArray()
        val pendingReplyStart = mutableMapOf<String, Long>()
        val pendingTurnByReply = mutableMapOf<String, JSONObject>()
        var isSpeaking = false
        var suppressUntilMs = 0L

        outCollectJob =
            scope.launch {
                voiceOut.events.collect { ev ->
                    when (ev) {
                        is VoiceOutEvent.Started -> {
                            isSpeaking = true
                            val now = SystemClock.elapsedRealtime()
                            val submitted = pendingReplyStart.remove(ev.replyId)
                            val latencyMs = if (submitted != null) now - submitted else -1L
                            val entry = pendingTurnByReply[ev.replyId]
                            if (entry != null) {
                                entry.put("replyStarted", true)
                                entry.put("replyFirstSoundMs", latencyMs)
                                val finalAt = entry.optLong("finalAtMs", now)
                                entry.put("finalToFirstSoundMs", now - finalAt)
                            }
                            Log.i(TAG, "reply started id=${ev.replyId} latencyMs=$latencyMs")
                            if (writeReport) writeTurnsReport(app, turns, "speaking")
                        }

                        is VoiceOutEvent.Finished -> {
                            isSpeaking = false
                            suppressUntilMs = SystemClock.elapsedRealtime() + 450L
                            val entry = pendingTurnByReply.remove(ev.replyId)
                            entry?.put("replyFinished", true)
                            Log.i(TAG, "reply finished id=${ev.replyId}")
                            if (writeReport) writeTurnsReport(app, turns, "listening")
                        }

                        is VoiceOutEvent.Stopped -> {
                            isSpeaking = false
                            suppressUntilMs = SystemClock.elapsedRealtime() + 250L
                            pendingTurnByReply.remove(ev.heard.replyId)
                            Log.i(TAG, "reply stopped id=${ev.heard.replyId} ms=${ev.heard.ms}")
                        }

                        is VoiceOutEvent.Failed -> {
                            isSpeaking = false
                            suppressUntilMs = SystemClock.elapsedRealtime() + 250L
                            val entry = pendingTurnByReply.remove(ev.heard.replyId)
                            entry?.put("replyFailed", ev.failure.kind.name)
                            Log.w(TAG, "reply failed id=${ev.heard.replyId} kind=${ev.failure.kind}")
                            if (writeReport) writeTurnsReport(app, turns, "reply_failed")
                        }
                    }
                }
            }

        setStatus("Listening (fake engine)...")
        if (writeReport) writeTurnsReport(app, turns, "listening")

        var currentTurnStartMs = 0L
        var currentTurnObj: JSONObject? = null
        var partialCount = 0

        activeJob =
            scope.launch {
                previousJob?.cancelAndJoin()
                Log.i(TAG, "round trip start useVoiceComm=$useVoiceComm")
                voiceIn.listen(words = true, audio = false).collect { event ->
                    val suppressed = isSpeaking || SystemClock.elapsedRealtime() < suppressUntilMs
                    when (event) {
                        is VoiceInEvent.SpeechStarted -> {
                            if (suppressed) return@collect
                            currentTurnStartMs = SystemClock.elapsedRealtime()
                            partialCount = 0
                            currentTurnObj =
                                JSONObject()
                                    .put("turnId", event.turnId)
                                    .put("startedAtMs", currentTurnStartMs)
                            setStatus("Hearing (${event.turnId})...")
                            Log.i(TAG, "turn start ${event.turnId}")
                        }

                        is VoiceInEvent.Heard -> {
                            if (suppressed) {
                                if (event.final) currentTurnObj = null
                                return@collect
                            }
                            if (!event.final) {
                                partialCount++
                            } else {
                                val now = SystemClock.elapsedRealtime()
                                val obj =
                                    currentTurnObj
                                        ?: JSONObject()
                                            .put("turnId", event.turnId)
                                            .put("startedAtMs", now)
                                obj.put("finalAtMs", now)
                                obj.put("durationMs", now - obj.optLong("startedAtMs", now))
                                obj.put("partialCount", partialCount)
                                obj.put("wordCount", if (event.text.isBlank()) 0 else event.text.trim().split(Regex("\\s+")).size)
                                obj.put("charCount", event.text.length)
                                if (writeReport) obj.put("text", event.text)
                                turns.put(obj)
                                currentTurnObj = null

                                Log.i(
                                    TAG,
                                    "turn final ${event.turnId} words=${obj.getInt("wordCount")} " +
                                        "chars=${obj.getInt("charCount")} partials=$partialCount",
                                )

                                if (event.text.isNotBlank()) {
                                    val replyId = "fake-${replyIds.incrementAndGet()}"
                                    val replyText =
                                        when (replyMode) {
                                            "short" -> "Got it."
                                            else -> "Got it: ${event.text}"
                                        }
                                    isSpeaking = true
                                    pendingReplyStart[replyId] = now
                                    pendingTurnByReply[replyId] = obj
                                    voiceOut.say(replyId, replyText)
                                    voiceOut.end(replyId)
                                    setStatus("Replying (${event.turnId})...")
                                } else {
                                    setStatus("Listening (empty turn ignored)...")
                                }
                                if (writeReport) writeTurnsReport(app, turns, "listening")
                            }
                        }

                        is VoiceInEvent.Audio -> Unit

                        is VoiceInEvent.Failed -> {
                            Log.w(TAG, "listen failed kind=${event.failure.kind}")
                            if (writeReport) {
                                writeTurnsReport(app, turns, "failed:${event.failure.kind}")
                            }
                            setStatus("Failed: ${event.failure.message}")
                        }
                    }
                }
                Log.i(TAG, "round trip ended")
                setStatus("Stopped")
                if (writeReport) writeTurnsReport(app, turns, "stopped")
            }
    }

    fun speakOnce(
        context: Context,
        text: String,
    ) {
        val app = context.applicationContext
        val voiceOut = EntryPoints.get(app, VoiceParts::class.java).voiceOut()
        val replyId = "tts-${replyIds.incrementAndGet()}"
        val t0 = SystemClock.elapsedRealtime()
        outCollectJob?.cancel()
        outCollectJob =
            scope.launch {
                voiceOut.events.collect { ev ->
                    when (ev) {
                        is VoiceOutEvent.Started -> Log.i(TAG, "tts test started id=${ev.replyId} firstSoundMs=${SystemClock.elapsedRealtime() - t0}")
                        is VoiceOutEvent.Finished -> Log.i(TAG, "tts test finished id=${ev.replyId} totalMs=${SystemClock.elapsedRealtime() - t0}")
                        is VoiceOutEvent.Failed -> Log.w(TAG, "tts test failed id=${ev.heard.replyId} kind=${ev.failure.kind}")
                        is VoiceOutEvent.Stopped -> Unit
                    }
                }
            }
        voiceOut.say(replyId, text)
        voiceOut.end(replyId)
        setStatus("Speaking test reply...")
    }

    fun stop(context: Context) {
        activeJob?.cancel()
        activeJob = null
        outCollectJob?.cancel()
        outCollectJob = null
        runCatching { EntryPoints.get(context.applicationContext, VoiceParts::class.java).voiceOut().stop() }
        setStatus("Stopped")
    }

    private fun writeStatusReport(
        context: Context,
        state: String,
        extra: JSONObject,
    ) {
        val root = JSONObject().put("state", state).put("extra", extra)
        File(context.filesDir, REPORT_FILE).writeText(root.toString(2))
    }

    private fun writeTurnsReport(
        context: Context,
        turns: JSONArray,
        state: String,
    ) {
        val root = JSONObject().put("state", state).put("turns", turns)
        File(context.filesDir, REPORT_FILE).writeText(root.toString(2))
    }
}

/**
 * Tiny debug-only screen so Android 12 allows starting the microphone foreground service cleanly.
 * Launched via `adb shell am start -n dev.burooj.cockpitradio/dev.burooj.cockpitradio.voice.VoiceDebugActivity`.
 */
class VoiceDebugActivity : Activity() {
    private lateinit var label: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        label =
            TextView(this).apply {
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
                text = VoiceDebugHarness.statusText
            }
        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(label)
            }
        setContentView(layout)
        VoiceDebugHarness.onStatus = { msg -> runOnUiThread { label.text = msg } }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let(::handleIntent)
    }

    override fun onDestroy() {
        VoiceDebugHarness.onStatus = null
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent) {
        when (intent.getStringExtra("cmd")) {
            "download" -> VoiceDebugHarness.startDownload(this, intent.getBooleanExtra("allow_metered", false))
            "start" ->
                VoiceDebugHarness.startRoundTrip(
                    this,
                    writeReport = intent.getBooleanExtra("write_report", false),
                    useVoiceComm = intent.getBooleanExtra("use_voice_comm", false),
                    replyMode = intent.getStringExtra("reply_mode") ?: "echo",
                )
            "speak" -> VoiceDebugHarness.speakOnce(this, intent.getStringExtra("text") ?: "Hello from Radio.")
            "stop" -> VoiceDebugHarness.stop(this)
        }
    }
}
