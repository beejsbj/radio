package dev.burooj.cockpitradio.calling

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.burooj.cockpitradio.voice.BenchmarkReplies
import dev.burooj.cockpitradio.voice.SpeechTuning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File

/**
 * Debug builds only (T-231): the speech probe. Inside the call that is running, it speaks fixed
 * bot replies through the call's own audio front, one after another, and records how long each
 * took to first audio and where the process and its busy threads ran meanwhile. The phone stays
 * locked; nothing goes to a bot and the microphone is never opened.
 *
 * Start a call first (CallService's START_CALL), then, from a shell:
 * `adb shell am startservice -n dev.burooj.cockpitradio/.calling.CallProbeService --es tag baseline
 *  --ei replies 10`
 * Options: `--ei warmup` (throw-away lines first, default 1), `--ei delay_ms` (wait before the first,
 * default 8000, so the start of this service has no part in the timing), `--ei gap_ms` (between
 * replies, default 3000), `--ei sample_ms` (default 500), `--ez first_sentence`, `--es priority`
 * (`audio`, `urgent_audio`, `display`, `foreground`), `--ez hint` (ADPF session), `--ez prime` (play
 * silence from the moment a reply arrives, OutputPrimer; defaults to what calls use, so a baseline
 * passes `--ez prime false`), `--ez silent_track`
 * (keep an AudioTrack playing silence for the whole run).
 * Results: `files/probe/<tag>.jsonl` (one line a reply) and `files/probe/status.txt`.
 *
 * Before each reply and every sample it checks that the screen is off, the phone locked and media
 * volume 0; if any is not, it ends the call and stops the run (someone picked the phone up).
 *
 * The service stops itself at once, so its own start doesn't hold the process up; the run goes on
 * in the call's process, which the call's foreground service keeps alive.
 */
class CallProbeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val options = Options.from(intent)
        val dir = File(filesDir, "probe").apply { mkdirs() }
        val status = File(dir, "status.txt")
        val runtime = Calls.current.value
        if (runtime == null) {
            status.writeText("failed ${options.tag}: no call running\n")
        } else if (running?.isActive == true) {
            status.appendText("refused ${options.tag}: a run is going\n")
        } else {
            val app = applicationContext
            running = scope.launch { run(app, runtime, options, File(dir, "${options.tag}.jsonl"), status) }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private suspend fun run(context: Context, runtime: CallRuntime, o: Options, out: File, status: File) {
        status.writeText("waiting ${o.tag}\n")
        val ready = withTimeoutOrNull(READY_TIMEOUT_MS) {
            runtime.state.first { it.phase !is CallPhase.Preparing && it.phase !is CallPhase.NeedsDownloadConsent }
        }
        if (ready == null) return status.writeText("failed ${o.tag}: speech not ready\n")
        val before = runtime.speechTuning
        runtime.speechTuning = o.tuning
        val silence = if (o.silentTrack) SilentTrack().also { it.start() } else null
        try {
            // Watched all through, not only before each reply: someone may pick the phone up in a pause.
            waitWhileSafe(o.delayMs, SAFETY_POLL_MS, { unsafe(context) })?.let { reason ->
                runtime.end()
                status.writeText("failed ${o.tag}: stopped before the first reply, $reason\n")
                return
            }
            out.delete()
            for (i in -o.warmup until o.replies) {
                val text = if (i < 0) WARMUP else BenchmarkReplies.all[i % BenchmarkReplies.all.size]
                unsafe(context)?.let { reason ->
                    runtime.end()
                    status.writeText("failed ${o.tag}: stopped before reply ${i + 1}, $reason\n")
                    return
                }
                status.writeText("running ${o.tag} ${i + 1}/${o.replies}\n")
                val line = speakOne(context, runtime, o, i, text)
                line.optString("stopped").takeIf { it.isNotEmpty() }?.let { reason ->
                    out.appendText(line.toString() + "\n")
                    status.writeText("failed ${o.tag}: stopped in reply ${i + 1}, $reason\n")
                    return
                }
                out.appendText(line.toString() + "\n")
                Log.i(TAG, "${o.tag} reply ${i + 1}: first audio ${line.opt("first_audio_ms")} ms")
                waitWhileSafe(o.gapMs, SAFETY_POLL_MS, { unsafe(context) })?.let { reason ->
                    runtime.end()
                    status.writeText("failed ${o.tag}: stopped after reply ${i + 1}, $reason\n")
                    return
                }
            }
            status.writeText("done ${o.tag}\n")
        } catch (e: Exception) {
            status.writeText("failed ${o.tag}: ${e.message}\n")
        } finally {
            silence?.stop()
            runtime.speechTuning = before
        }
    }

    private suspend fun speakOne(context: Context, runtime: CallRuntime, o: Options, index: Int, text: String): JSONObject {
        val id = "probe-${o.tag}-${index + 1}-${SystemClock.elapsedRealtime()}"
        val startedAt = SystemClock.elapsedRealtime()
        val faultsBefore = ProcSampler.majorFaults()
        val mem = ProcSampler.memKb()
        val recorder = ProcSampler.Recorder(startedAt)
        val timing = scope.async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(REPLY_TIMEOUT_MS) { runtime.spoken.first { it.utteranceId == id } }
        }
        var stopped: String? = null
        val sampler = scope.launch {
            while (isActive) {
                delay(o.sampleMs)
                recorder.sample(SystemClock.elapsedRealtime(), importance())
                unsafe(context)?.let { reason ->
                    stopped = reason
                    runtime.end()
                    timing.cancel()
                    return@launch
                }
            }
        }
        runtime.speakForProbe(id, text)
        val t = runCatching { timing.await() }.getOrNull()
        sampler.cancel()
        return JSONObject()
            .put("tag", o.tag).put("reply", index + 1).put("warmup", index < 0).put("chars", text.length)
            .put("first_audio_ms", t?.firstAudioMs).put("render_ms", t?.renderMs).put("audio_ms", t?.audioMs)
            .put("chunks", t?.chunks).put("underruns", t?.underruns).put("gaps", t?.gaps).put("gap_ms", t?.gapMs).put("failed", t?.failed ?: if (t == null) "timed out" else null)
            .put("major_faults", ProcSampler.majorFaults() - faultsBefore)
            .put("mem_kb", JSONObject(mem.toMap()))
            .put("tuning", o.tuning.toString()).put("silent_track", o.silentTrack)
            .put("placement", recorder.summary())
            .put("stopped", stopped)
    }

    /** Why it isn't safe to go on speaking, or null: someone may have picked the phone up. */
    private fun unsafe(context: Context): String? {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val audio = context.getSystemService(AudioManager::class.java)
        return when {
            power.isInteractive -> "the screen is on"
            !keyguard.isKeyguardLocked -> "the phone is unlocked"
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0 -> "media volume is not 0"
            else -> null
        }
    }

    private fun importance(): Int =
        ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance

    data class Options(
        val tag: String,
        val replies: Int,
        val warmup: Int,
        val delayMs: Long,
        val gapMs: Long,
        val sampleMs: Long,
        val tuning: SpeechTuning,
        val silentTrack: Boolean,
    ) {
        companion object {
            fun from(intent: Intent?): Options {
                val priority = when (intent?.getStringExtra("priority")) {
                    "audio" -> Process.THREAD_PRIORITY_AUDIO
                    "urgent_audio" -> Process.THREAD_PRIORITY_URGENT_AUDIO
                    "display" -> Process.THREAD_PRIORITY_DISPLAY
                    "foreground" -> Process.THREAD_PRIORITY_FOREGROUND
                    else -> null
                }
                val calls = SpeechTuning() // what a call uses
                return Options(
                    tag = intent?.getStringExtra("tag") ?: "probe",
                    replies = intent?.getIntExtra("replies", 10) ?: 10,
                    warmup = intent?.getIntExtra("warmup", 1) ?: 1,
                    delayMs = (intent?.getIntExtra("delay_ms", 8_000) ?: 8_000).toLong(),
                    gapMs = (intent?.getIntExtra("gap_ms", 3_000) ?: 3_000).toLong(),
                    sampleMs = (intent?.getIntExtra("sample_ms", 500) ?: 500).toLong(),
                    tuning = SpeechTuning(
                        firstSentenceAlone = intent?.getBooleanExtra("first_sentence", false) ?: false,
                        synthesisPriority = priority,
                        performanceHint = intent?.getBooleanExtra("hint", false) ?: false,
                        primeOutput = intent?.getBooleanExtra("prime", calls.primeOutput) ?: calls.primeOutput,
                    ),
                    silentTrack = intent?.getBooleanExtra("silent_track", false) ?: false,
                )
            }
        }
    }

    /** An AudioTrack playing zeros on the media stream, to see whether active playback changes placement. */
    private class SilentTrack {
        private var job: Job? = null

        fun start() {
            job = scope.launch(Dispatchers.IO) {
                val rate = 24_000
                val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(min * 2)
                    .build()
                val zeros = ShortArray(rate / 10)
                try {
                    track.play()
                    while (isActive) track.write(zeros, 0, zeros.size)
                } finally {
                    runCatching { track.stop() }
                    track.release()
                }
            }
        }

        fun stop() {
            job?.cancel()
        }
    }

    companion object {
        private const val TAG = "RadioProbe"
        private const val WARMUP = "Okay, I'm here."
        private const val READY_TIMEOUT_MS = 300_000L
        private const val REPLY_TIMEOUT_MS = 240_000L
        /** How often the phone is checked while the probe waits between replies. */
        private const val SAFETY_POLL_MS = 500L
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        @Volatile private var running: Job? = null
    }
}
