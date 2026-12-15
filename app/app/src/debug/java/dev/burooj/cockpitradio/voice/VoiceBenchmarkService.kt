package dev.burooj.cockpitradio.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import audio.soniqo.speech.ModelManager
import audio.soniqo.speech.PipelineMode
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechPipeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The voice bake-off (T-212), debug builds only. It times how long each speech engine takes from
 * the request to the first audio buffer, over [BenchmarkReplies], and renders the voice samples.
 * Audio goes to buffers and to WAV files inside the app's private storage: nothing is played, so
 * the media volume never matters.
 *
 *     adb shell am start-foreground-service -n dev.burooj.cockpitradio/.voice.VoiceBenchmarkService \
 *         -a dev.burooj.cockpitradio.action.RUN_BENCHMARK [--es engines kokoro,supertonic] [--ei rounds 5]
 *
 * Each round loads each engine's pipeline afresh, speaks one throw-away line, then speaks the ten
 * replies once, so engines alternate through the run and neither always benefits from a cooler or
 * warmer phone. Results land in `files/bench/`: `results.json` (every sample), `status.txt` while
 * it runs, `done` at the end, and `ended` once the worker has stopped writing, however it ended. If `files/bench/samples.json` exists (see
 * app/proof/make-sample-spec.py), the samples are rendered to WAV files in `files/bench/samples/` after the
 * timing. `app/proof/bakeoff-locked-proof.sh` runs all of it while the phone is locked.
 */
class VoiceBenchmarkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Read by onStartCommand on the main thread and cleared by the run on a worker thread.
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_RUN) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (running) return START_NOT_STICKY
        running = true
        val engines = (intent.getStringExtra(EXTRA_ENGINES) ?: "kokoro,supertonic")
            .split(',').mapNotNull { VoiceEngine.fromId(it.trim()) }
        val rounds = intent.getIntExtra(EXTRA_ROUNDS, 5)
        val replyCount = intent.getIntExtra(EXTRA_REPLIES, BenchmarkReplies.all.size)
        scope.launch {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "radio:bench").apply { acquire(60 * 60 * 1000L) }
            try {
                run(engines, rounds, replyCount)
            } catch (e: CancellationException) {
                status("stopped")
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "benchmark failed", e)
                status("failed: ${e.javaClass.simpleName}: ${e.message}")
                File(benchDir(), "failed").writeText("${e.javaClass.simpleName}: ${e.message}\n")
            } finally {
                lock.release()
                // The worker writes nothing after this: the bake-off marks a copy fetched only once it is here
                // (T-364). A stop cancels the scope, which ends the run at its next check, not mid-synthesis.
                runCatching { File(benchDir(), "ended").writeText("${System.currentTimeMillis()}\n") }
                    .onFailure { Log.e(TAG, "could not write benchmark ended marker", it) }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                running = false
            }
        }
        return START_NOT_STICKY
    }

    private fun benchDir() = File(filesDir, "bench").apply { mkdirs() }

    private fun status(text: String) {
        Log.i(TAG, text)
        File(benchDir(), "status.txt").writeText("${SystemClock.elapsedRealtime()} $text\n")
    }

    /** The engine's models on disk (downloaded the first time), as the call itself prepares them. */
    private suspend fun ensure(engine: VoiceEngine): String {
        val dir = ModelManager.ensureModels(applicationContext, ttsModel = engine.model, enableEnhancer = false)
        if (engine == VoiceEngine.Kokoro) VoiceAssets.ensureKokoroVoices(File(dir))
        return dir
    }

    /** Load the models into a pipeline: what a call does when it opens. */
    private fun build(dir: String, engine: VoiceEngine) = SpeechPipeline(
        SpeechConfig(modelDir = dir, ttsModel = engine.model, pipelineMode = PipelineMode.TRANSCRIBE_ONLY, enableEnhancer = false),
    )

    private data class Heard(val firstMs: Double, val totalMs: Double, val audioMs: Double, val chunks: Int, val sampleRate: Int, val pcm: ByteArray)

    /** One request, timed from the call to the first buffer the engine hands back. */
    private fun speak(pipeline: SpeechPipeline, text: String, voice: String, keepAudio: Boolean): Heard {
        var first = -1L
        var chunks = 0
        var bytes = 0L
        var rate = 0
        val audio = if (keepAudio) ByteArrayOutputStream() else null
        val start = System.nanoTime()
        pipeline.synthesizeStreaming(text, "en", voice) { chunk, _ ->
            if (first < 0) first = System.nanoTime()
            chunks++
            bytes += chunk.pcm16.size
            rate = chunk.sampleRate
            audio?.write(chunk.pcm16)
        }
        val end = System.nanoTime()
        check(first >= 0) { "the engine produced no audio for: $text" }
        return Heard(
            firstMs = (first - start) / 1e6,
            totalMs = (end - start) / 1e6,
            audioMs = bytes / 2.0 / rate * 1000.0,
            chunks = chunks,
            sampleRate = rate,
            pcm = audio?.toByteArray() ?: ByteArray(0),
        )
    }

    private suspend fun run(engines: List<VoiceEngine>, rounds: Int, replyCount: Int) {
        val replies = BenchmarkReplies.all.take(replyCount)
        val samples = JSONArray()
        val loads = JSONArray()
        val started = System.currentTimeMillis()
        status("starting: engines=${engines.joinToString { it.id }} rounds=$rounds replies=${replies.size}")
        for (round in 1..rounds) {
            for (engine in engines) {
                status("round $round/$rounds ${engine.id}: preparing")
                val dir = ensure(engine)
                val thermalBefore = thermal()
                val loadStart = System.nanoTime()
                val pipeline = build(dir, engine)
                // Freed whatever happens: a failed request must not leave the loaded models behind.
                try {
                    val loadMs = (System.nanoTime() - loadStart) / 1e6
                    val warm = speak(pipeline, WARM_UP, "", keepAudio = false)
                    val load = JSONObject().put("round", round).put("engine", engine.id)
                        .put("load_ms", loadMs).put("first_request_ms", warm.firstMs).put("thermal", thermalBefore)
                    loads.put(load)
                    File(benchDir(), "loads.jsonl").appendText(load.toString() + "\n")
                    Log.i(TAG, "load $load")
                    replies.forEachIndexed { index, text ->
                        currentCoroutineContext().ensureActive()
                        status("round $round/$rounds ${engine.id}: reply ${index + 1}/${replies.size}")
                        val heard = speak(pipeline, text, "", keepAudio = false)
                        currentCoroutineContext().ensureActive()
                        val sample = JSONObject()
                            .put("engine", engine.id).put("round", round).put("reply", index + 1)
                            .put("first_audio_ms", heard.firstMs).put("total_ms", heard.totalMs)
                            .put("audio_ms", heard.audioMs).put("chunks", heard.chunks).put("sample_rate", heard.sampleRate)
                        samples.put(sample)
                        // One line per sample as it lands, so a long run can be read while it goes.
                        File(benchDir(), "samples.jsonl").appendText(sample.toString() + "\n")
                        Log.i(TAG, "sample $sample")
                    }
                    Log.i(TAG, "round $round ${engine.id} done (load ${"%.0f".format(loadMs)} ms)")
                } finally {
                    runCatching { pipeline.close() }
                }
            }
        }
        File(benchDir(), "results.json").writeText(
            JSONObject()
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
                .put("started_epoch_ms", started).put("finished_epoch_ms", System.currentTimeMillis())
                .put("rounds", rounds).put("replies", JSONArray(replies))
                .put("battery_percent", battery()).put("thermal_at_end", thermal())
                .put("loads", loads).put("samples", samples)
                .toString(1),
        )
        renderSamples(engines)
        File(benchDir(), "done").writeText("${System.currentTimeMillis()}\n")
        status("done")
    }

    /** Voice samples from `samples.json`: a list of {bot, engine, voice, text}. */
    private suspend fun renderSamples(engines: List<VoiceEngine>) {
        val spec = File(benchDir(), "samples.json")
        if (!spec.exists()) return
        val list = JSONArray(spec.readText())
        val out = File(benchDir(), "samples").apply { mkdirs() }
        for (engine in engines) {
            status("samples: preparing ${engine.id}")
            val pipeline = build(ensure(engine), engine)
            // Closed however the samples end: a sample that throws would otherwise leak the pipeline.
            try {
                for (i in 0 until list.length()) {
                    val item = list.getJSONObject(i)
                    if (item.getString("engine") != engine.id) continue
                    currentCoroutineContext().ensureActive()
                    val heard = speak(pipeline, item.getString("text"), item.getString("voice"), keepAudio = true)
                    currentCoroutineContext().ensureActive()
                    File(out, "${engine.id}-${item.getString("bot")}-${item.getString("voice")}.wav").writeBytes(wav(heard.pcm, heard.sampleRate))
                    status("samples: ${engine.id} ${item.getString("bot")}")
                }
            } finally {
                runCatching { pipeline.close() }
            }
        }
    }

    private fun wav(pcm16: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm16.size).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(pcm16.size)
        return header.array() + pcm16
    }

    private fun battery(): Int = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun thermal(): Int = getSystemService(PowerManager::class.java).currentThermalStatus

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Benchmark", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Voice benchmark")
            .setContentText("Timing the speech engines (debug build)")
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_RUN = "dev.burooj.cockpitradio.action.RUN_BENCHMARK"
        const val EXTRA_ENGINES = "engines"
        const val EXTRA_ROUNDS = "rounds"
        const val EXTRA_REPLIES = "replies"
        private const val WARM_UP = "Hello there."
        private const val CHANNEL = "benchmark"
        private const val NOTIFICATION_ID = 22
        private const val TAG = "RadioBench"
    }
}
