package dev.burooj.cockpitradio.voice

import android.content.ContextWrapper
import audio.soniqo.speech.PipelineState
import audio.soniqo.speech.SpeechConfig
import audio.soniqo.speech.SpeechEvent
import audio.soniqo.speech.SpeechPipeline
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.VoiceInEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioVoiceInTest {
    private class FakePipeline : SpeechPipeline {
        private val _events = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 32)
        override val events: SharedFlow<SpeechEvent> = _events.asSharedFlow()
        override val state: PipelineState = PipelineState.Listening
        override val nnapiFallbackReason: String? = null
        var startCalls = 0
        var cancelCalls = 0
        var closeCalls = 0

        override fun start() {
            startCalls++
        }

        override fun stop() = Unit

        override fun cancelCurrentTurn() {
            cancelCalls++
        }

        val pushed = java.util.concurrent.CopyOnWriteArrayList<FloatArray>()

        @Volatile
        var pushFails = false

        override fun pushAudio(samples: FloatArray) {
            if (pushFails) error("native recognizer failed")
            pushed += samples
        }

        override fun resumeListening() = Unit

        override fun close() {
            closeCalls++
        }

        suspend fun emit(event: SpeechEvent) = _events.emit(event)
    }

    private class FakeCapture(
        private val framesToEmit: List<ShortArray> = emptyList(),
    ) : AudioCaptureSource {
        @Volatile
        var closed = false

        override fun open(
            sampleRate: Int,
            frameSize: Int,
        ): AudioCaptureSession =
            object : AudioCaptureSession {
                init {
                    closed = false
                }

                private var idx = 0

                override fun read(buffer: ShortArray): Int {
                    if (closed) return -1
                    if (idx < framesToEmit.size) {
                        val src = framesToEmit[idx++]
                        src.copyInto(buffer, endIndex = minOf(src.size, buffer.size))
                        return minOf(src.size, buffer.size)
                    }
                    Thread.sleep(10)
                    return 0
                }

                override fun close() {
                    closed = true
                }
            }
    }

    private class FakeModelPlatform(
        var ready: Boolean = true,
        var net: ModelNetwork = ModelNetwork.Unmetered,
        var bytes: Long = 100_000_000L,
    ) : ModelPlatform {
        override fun isReady(context: android.content.Context): Boolean = ready

        override fun modelDir(context: android.content.Context): String = "/fake/models"

        override fun bytesToFetch(context: android.content.Context): Long = if (ready) 0L else bytes

        override fun network(context: android.content.Context): ModelNetwork = net

        override fun networkChanges(context: android.content.Context): Flow<ModelNetwork> = MutableSharedFlow()

        override suspend fun ensure(
            context: android.content.Context,
            onPercent: (Int) -> Unit,
        ): String = "/fake/models"
    }

    private fun fakeContext() = ContextWrapper(null)

    private fun awaitStarted(
        pipeline: FakePipeline,
        pump: () -> Unit,
    ) {
        val deadline = System.currentTimeMillis() + 2_000L
        while (pipeline.startCalls == 0 && System.currentTimeMillis() < deadline) {
            pump()
            Thread.sleep(5)
        }
    }

    @Test
    fun `missing mic permission emits Failed with NOT_ALLOWED and ends`() =
        runTest(StandardTestDispatcher()) {
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    hasMicPermission = { false },
                    serviceControl = {},
                )
            val events = voiceIn.listen(words = true).toList()
            assertEquals(1, events.size)
            val failed = events.single() as VoiceInEvent.Failed
            assertEquals(Failure.Kind.NOT_ALLOWED, failed.failure.kind)
        }

    @Test
    fun `failing to start leaves Radio able to listen again`() =
        runTest(StandardTestDispatcher()) {
            val platform = FakeModelPlatform(ready = false, net = ModelNetwork.Mobile)
            val serviceStates = mutableListOf<Boolean>()
            var microphoneTried = false
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = SpeechModelStore(backgroundScope, platform),
                    captureSource =
                        object : AudioCaptureSource {
                            override fun open(
                                sampleRate: Int,
                                frameSize: Int,
                            ): AudioCaptureSession? = null.also { microphoneTried = true }
                        },
                    hasMicPermission = { true },
                    serviceControl = { serviceStates += it },
                )
            repeat(2) {
                val failed = voiceIn.listen(words = true).toList().single() as VoiceInEvent.Failed
                assertEquals(Failure.Kind.OFFLINE, failed.failure.kind)
            }
            repeat(2) {
                val failed = voiceIn.listen(words = false, audio = true).toList().single() as VoiceInEvent.Failed
                assertEquals("The microphone is unavailable right now.", failed.failure.message)
            }
            assertTrue(microphoneTried)
            assertEquals(listOf(true, false, true, false, true, false, true, false), serviceStates)
        }

    @Test
    fun `3 second pause mid-sentence stays in one turn`() =
        runTest(StandardTestDispatcher()) {
            val pipeline = FakePipeline()
            val capture = FakeCapture()
            val scorer =
                object : TurnScorer {
                    var nextP = 0.2f

                    override fun completeProbability(audio: FloatArray): Float = nextP

                    override fun close() = Unit
                }
            val store = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true))
            val serviceStates = mutableListOf<Boolean>()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = store,
                    captureSource = capture,
                    buildPipeline = { _: SpeechConfig -> pipeline },
                    loadTurnScorer = { scorer },
                    hasMicPermission = { true },
                    serviceControl = { serviceStates += it },
                    clockMs = { testScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = dispatcher,
                )

            val received = mutableListOf<VoiceInEvent>()
            val job = launch { voiceIn.listen(words = true).collect { received += it } }
            runCurrent()
            awaitStarted(pipeline) { runCurrent() }
            advanceUntilIdle()
            assertTrue(voiceIn.modelsLoaded)
            assertEquals(listOf(true), serviceStates)

            // First half of sentence, followed by a 3-second pause.
            pipeline.emit(SpeechEvent.SpeechStarted)
            advanceUntilIdle()
            pipeline.emit(SpeechEvent.PartialTranscription("Remind me to buy", 0.9f))
            advanceUntilIdle()
            pipeline.emit(SpeechEvent.SpeechEnded)
            pipeline.emit(SpeechEvent.TranscriptionCompleted("Remind me to buy", 0.95f, 80f))
            advanceTimeBy(3_000L)
            runCurrent()

            // Must NOT have committed yet!
            assertFalse(received.any { it is VoiceInEvent.Heard && it.final }, "3 s pause must not split the turn: $received")

            // Resume after 3 s and finish.
            scorer.nextP = 0.92f
            pipeline.emit(SpeechEvent.SpeechStarted)
            pipeline.emit(SpeechEvent.SpeechEnded)
            pipeline.emit(SpeechEvent.TranscriptionCompleted("milk and eggs tomorrow.", 0.96f, 90f))
            advanceTimeBy(1_000L)
            runCurrent()

            val startedEvents = received.filterIsInstance<VoiceInEvent.SpeechStarted>()
            val finalEvents = received.filterIsInstance<VoiceInEvent.Heard>().filter { it.final }
            assertEquals(1, startedEvents.size, "only one SpeechStarted for the whole turn")
            assertEquals(1, finalEvents.size, "exactly one final Heard")
            assertEquals(startedEvents.single().turnId, finalEvents.single().turnId)
            assertEquals("Remind me to buy milk and eggs tomorrow.", finalEvents.single().text)

            // Stopping collection closes mic and service, but keeps models loaded!
            job.cancel()
            advanceUntilIdle()
            assertTrue(voiceIn.modelsLoaded, "models must stay loaded after stopping listen")
            assertEquals(0, pipeline.closeCalls)
            assertEquals(listOf(true, false), serviceStates)
        }

    @Test
    fun `noise only turn still emits exactly one empty final Heard`() =
        runTest(StandardTestDispatcher()) {
            val pipeline = FakePipeline()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true))
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = store,
                    captureSource = FakeCapture(),
                    buildPipeline = { pipeline },
                    loadTurnScorer = { null },
                    hasMicPermission = { true },
                    serviceControl = {},
                    clockMs = { testScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = dispatcher,
                )

            val received = mutableListOf<VoiceInEvent>()
            val job = launch { voiceIn.listen(words = true).collect { received += it } }
            runCurrent()
            awaitStarted(pipeline) { runCurrent() }
            advanceUntilIdle()

            pipeline.emit(SpeechEvent.SpeechStarted)
            pipeline.emit(SpeechEvent.SpeechEnded)
            pipeline.emit(SpeechEvent.TranscriptionCompleted("", 0f, 10f))
            advanceTimeBy(1_000L)
            advanceUntilIdle()

            val starts = received.filterIsInstance<VoiceInEvent.SpeechStarted>()
            val finals = received.filterIsInstance<VoiceInEvent.Heard>().filter { it.final }
            assertEquals(1, starts.size)
            assertEquals(1, finals.size)
            assertEquals("", finals.single().text)
            assertEquals(starts.single().turnId, finals.single().turnId)
            job.cancel()
        }

    @Test
    fun `recognition hears silence while Radio itself is talking`() =
        runTest(StandardTestDispatcher()) {
            for (talking in listOf(true, false)) {
                val pipeline = FakePipeline()
                val voiceIn =
                    RadioVoiceIn(
                        context = fakeContext(),
                        modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                        captureSource = FakeCapture(framesToEmit = listOf(ShortArray(512) { 8_000 })),
                        buildPipeline = { pipeline },
                        loadTurnScorer = { null },
                        hasMicPermission = { true },
                        serviceControl = {},
                        ioDispatcher = Dispatchers.IO,
                        inferenceDispatcher = StandardTestDispatcher(testScheduler),
                        ownVoice = OwnVoice().apply { if (talking) speaking("A reply.") },
                    )
                val job = launch { voiceIn.listen(words = true).collect {} }
                val deadline = System.currentTimeMillis() + 2_000L
                while (pipeline.pushed.isEmpty() && System.currentTimeMillis() < deadline) {
                    runCurrent()
                    Thread.sleep(5)
                }
                assertEquals(512, pipeline.pushed.first().size)
                assertEquals(talking, pipeline.pushed.first().all { it == 0f })
                job.cancel()
                advanceUntilIdle()
            }
        }

    @Test
    fun `talking over Radio passes on a question, and keeps mm-hm to itself`() =
        runTest(StandardTestDispatcher()) {
            for ((said, passedOn) in listOf("Mm-hm." to false, "What about Friday then?" to true)) {
                val pipeline = FakePipeline()
                val done = java.util.concurrent.CopyOnWriteArrayList<String>()
                val own = OwnVoice().apply { speaking("The ferry runs every twenty minutes.") }
                own.controls =
                    object : OwnVoice.Controls {
                        override fun fade() {
                            done += "fade"
                        }

                        override fun restore() {
                            done += "restore"
                        }

                        override fun stop() {
                            done += "stop"
                        }
                    }
                val noise = kotlin.random.Random(1)
                val quiet = List(20) { ShortArray(512) { noise.nextInt(-3, 3).toShort() } }
                val voice = List(12) { ShortArray(512) { noise.nextInt(-2_000, 2_000).toShort() } }
                val voiceIn =
                    RadioVoiceIn(
                        context = fakeContext(),
                        modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                        captureSource = FakeCapture(framesToEmit = quiet + voice),
                        buildPipeline = { pipeline },
                        loadTurnScorer = { null },
                        hasMicPermission = { true },
                        serviceControl = {},
                        ioDispatcher = Dispatchers.IO,
                        inferenceDispatcher = StandardTestDispatcher(testScheduler),
                        ownVoice = own,
                        microphone = MicrophoneOwnershipCoordinator(),
                    )
                val events = mutableListOf<VoiceInEvent>()
                val job = launch { voiceIn.listen(words = true).collect { events += it } }
                val deadline = System.currentTimeMillis() + 2_000L
                while (pipeline.pushed.size < 32 && System.currentTimeMillis() < deadline) {
                    runCurrent()
                    Thread.sleep(5)
                }
                assertEquals(listOf("fade"), done.toList())
                assertTrue(pipeline.pushed.any { frame -> frame.any { it != 0f } })

                pipeline.emit(SpeechEvent.SpeechStarted)
                runCurrent()
                assertTrue(events.isEmpty())
                pipeline.emit(SpeechEvent.SpeechEnded)
                pipeline.emit(SpeechEvent.TranscriptionCompleted(text = said, confidence = 1f, sttMs = 10f))
                // Real time runs the clock, so only the wait for the end of the turn is virtual.
                advanceTimeBy(10_000)
                runCurrent()
                val turn = events.filterIsInstance<VoiceInEvent.SpeechStarted>().singleOrNull()
                val final = events.filterIsInstance<VoiceInEvent.Heard>().singleOrNull { it.final }
                assertEquals(if (passedOn) said else null, final?.text)
                assertEquals(final?.turnId, turn?.turnId)
                assertEquals(listOf("fade", if (passedOn) "stop" else "restore"), done.toList())
                job.cancel()
                advanceUntilIdle()
            }
        }

    @Test
    fun `failed recognition is reported and Radio can listen again`() =
        runTest(StandardTestDispatcher()) {
            for (pushFails in listOf(true, false)) {
                val pipeline = FakePipeline()
                val voiceIn =
                    RadioVoiceIn(
                        context = fakeContext(),
                        modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                        captureSource = FakeCapture(framesToEmit = listOf(ShortArray(512) { 100 })),
                        buildPipeline = { pipeline },
                        loadTurnScorer = { null },
                        hasMicPermission = { true },
                        serviceControl = {},
                        ioDispatcher = Dispatchers.IO,
                        inferenceDispatcher = StandardTestDispatcher(testScheduler),
                    )
                repeat(2) { round ->
                    pipeline.pushFails = pushFails
                    val received = mutableListOf<VoiceInEvent>()
                    val job = launch { voiceIn.listen(words = true).collect { received += it } }
                    val deadline = System.currentTimeMillis() + 2_000L
                    while (job.isActive && System.currentTimeMillis() < deadline) {
                        runCurrent()
                        if (!pushFails && pipeline.startCalls > 0) {
                            pipeline.emit(SpeechEvent.SpeechStarted)
                            pipeline.emit(SpeechEvent.Error("native recognizer failed"))
                        }
                        Thread.sleep(5)
                    }
                    assertTrue(job.isCompleted, "round $round ends")
                    val failure = (received.last() as VoiceInEvent.Failed).failure
                    assertEquals("Couldn't make out the words. Try again.", failure.message)
                    assertEquals(1, received.count { it is VoiceInEvent.Failed })
                }
            }
        }

    @Test
    fun `words false skips model loading and emits Audio frames`() =
        runTest(StandardTestDispatcher()) {
            var builtPipeline = false
            val capture = FakeCapture(framesToEmit = listOf(ShortArray(512) { 100 }))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = false))
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = store,
                    captureSource = capture,
                    buildPipeline = {
                        builtPipeline = true
                        FakePipeline()
                    },
                    loadTurnScorer = { null },
                    hasMicPermission = { true },
                    serviceControl = {},
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = dispatcher,
                )

            val first = voiceIn.listen(words = false, audio = true).first()
            assertTrue(first is VoiceInEvent.Audio)
            assertFalse(builtPipeline)
            assertEquals(16_000, (first as VoiceInEvent.Audio).frame.sampleRate)
            assertEquals(512, first.frame.samples.size)
        }

    @Test
    fun `hold on keeps the turn open and send now ends it at once, both without their words`() =
        runTest(StandardTestDispatcher()) {
            val pipeline = FakePipeline()
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                    captureSource = FakeCapture(),
                    buildPipeline = { pipeline },
                    loadTurnScorer = { null },
                    hasMicPermission = { true },
                    serviceControl = {},
                    clockMs = { testScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = StandardTestDispatcher(testScheduler),
                    microphone = MicrophoneOwnershipCoordinator(),
                )
            val heard = mutableListOf<VoiceInEvent.Heard>()
            val job = launch { voiceIn.listen(words = true).collect { if (it is VoiceInEvent.Heard) heard += it } }
            runCurrent()
            awaitStarted(pipeline) { runCurrent() }

            suspend fun stretch(text: String) {
                pipeline.emit(SpeechEvent.SpeechStarted)
                pipeline.emit(SpeechEvent.SpeechEnded)
                pipeline.emit(SpeechEvent.TranscriptionCompleted(text, 1f, 10f))
                runCurrent()
            }
            stretch("Text Sam I'm late")
            stretch("Hold on.")
            advanceTimeBy(50_000)
            assertTrue(heard.none { it.final })
            stretch("and save me a seat")
            stretch("Send now.")
            assertEquals("Text Sam I'm late and save me a seat", heard.single { it.final }.text)
            job.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `an engine that takes sound hears him while Radio talks`() =
        runTest(StandardTestDispatcher()) {
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    captureSource = FakeCapture(framesToEmit = List(200) { ShortArray(512) { 8_000 } }),
                    hasMicPermission = { true },
                    serviceControl = {},
                    ioDispatcher = Dispatchers.IO,
                    ownVoice = OwnVoice().apply { speaking("A reply.") },
                    microphone = MicrophoneOwnershipCoordinator(),
                )
            val heard = voiceIn.listen(words = false, audio = true).take(200).toList()
            assertTrue(heard.all { event -> (event as VoiceInEvent.Audio).frame.samples.any { it != 0.toShort() } })
        }

    /** Loud frames are his voice, softer ones somebody else's. */
    private fun knowing(
        dir: java.io.File,
        clock: () -> Long,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): VoiceChecks {
        val his = HisVoice(java.io.File(dir, "his-voice")).apply { learn(floatArrayOf(1f, 0f)) }
        val source =
            object : VoicePrintSource {
                override fun missing() = 0L to false

                override suspend fun fetch(onPercent: (Int) -> Unit) = Unit

                override fun open() =
                    object : VoicePrinter {
                        // Speech is raised to one level first, so what tells them apart is its shape.
                        override fun print(speech: FloatArray) = if (speech.average() > 0.05) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
                    }
            }
        return VoiceChecks(his, source, dispatcher, clock)
    }

    @Test
    fun `once he is known, only his words get through, and nobody else keeps his turn open`(
        @org.junit.jupiter.api.io.TempDir dir: java.io.File,
    ) = runTest(StandardTestDispatcher()) {
        val his = ShortArray(512) { 8_000 }
        val other = ShortArray(512) { if (it % 2 == 0) 8_000 else -8_000 }
        for ((voices, passed) in listOf(
            listOf(his) to listOf("first words here."),
            listOf(other) to emptyList(),
            listOf(his, other) to listOf("first words here."),
            listOf(other, his) to listOf("second words here."),
        )) {
            val pipeline = FakePipeline()
            val frames = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
            val capture =
                object : AudioCaptureSource {
                    override fun open(
                        sampleRate: Int,
                        frameSize: Int,
                    ) = object : AudioCaptureSession {
                        override fun read(buffer: ShortArray): Int {
                            val frame = frames.poll(5, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return 0
                            frame.copyInto(buffer)
                            return frame.size
                        }

                        override fun close() = Unit
                    }
                }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                    captureSource = capture,
                    buildPipeline = { pipeline },
                    loadTurnScorer = { null },
                    hasMicPermission = { true },
                    serviceControl = {},
                    clockMs = { testScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = dispatcher,
                    microphone = MicrophoneOwnershipCoordinator(),
                    hisVoice = knowing(dir, { testScheduler.currentTime }, dispatcher),
                )
            val events = mutableListOf<VoiceInEvent>()
            val job = launch { voiceIn.listen(words = true).collect { events += it } }
            awaitStarted(pipeline) { runCurrent() }
            runCurrent()

            suspend fun hear(sound: List<ShortArray>) {
                val before = pipeline.pushed.size
                frames += sound
                val deadline = System.currentTimeMillis() + 2_000L
                while (pipeline.pushed.size < before + sound.size && System.currentTimeMillis() < deadline) {
                    runCurrent()
                    Thread.sleep(2)
                }
            }
            voices.forEachIndexed { i, voice ->
                hear(List(20) { ShortArray(512) })
                pipeline.emit(SpeechEvent.SpeechStarted)
                runCurrent()
                hear(List(40) { voice })
                pipeline.emit(SpeechEvent.PartialTranscription("some words", 1f))
                runCurrent()
                pipeline.emit(SpeechEvent.SpeechEnded)
                pipeline.emit(SpeechEvent.TranscriptionCompleted(if (i == 0) "first words here." else "second words here.", 1f, 10f))
                runCurrent()
            }
            advanceTimeBy(10_000)
            runCurrent()
            val finals = events.filterIsInstance<VoiceInEvent.Heard>().filter { it.final }
            assertEquals(passed, finals.map { it.text }, "${voices.size} voices, his first: ${voices.first() === his}")
            assertEquals(finals.map { it.turnId }, events.filterIsInstance<VoiceInEvent.SpeechStarted>().map { it.turnId })
            assertEquals(passed.isEmpty(), events.isEmpty())
            job.cancel()
            advanceUntilIdle()
        }
    }

    private suspend fun FakePipeline.starts() = emit(SpeechEvent.SpeechStarted)

    private suspend fun FakePipeline.words(text: String) {
        // The library says that speech ended only when it begins to write the words down.
        emit(SpeechEvent.SpeechEnded)
        emit(SpeechEvent.TranscriptionCompleted(text, 1f, 300f))
    }

    /**
     * Whole turns in the orders the library can give (speech-core cc2a5a4): a start comes at once, but the end and the
     * words only when its one worker gets to that stretch. Sound stored while Radio was starting comes all at once, so
     * the worker is then behind (#150).
     */
    private fun finals(script: suspend TestScope.(FakePipeline, List<String>) -> Unit) =
        runTest(StandardTestDispatcher()) {
            val pipeline = FakePipeline()
            val voiceIn =
                RadioVoiceIn(
                    context = fakeContext(),
                    modelStore = SpeechModelStore(backgroundScope, FakeModelPlatform(ready = true)),
                    captureSource = FakeCapture(),
                    buildPipeline = { pipeline },
                    loadTurnScorer = { null },
                    hasMicPermission = { true },
                    serviceControl = {},
                    clockMs = { testScheduler.currentTime },
                    ioDispatcher = Dispatchers.IO,
                    inferenceDispatcher = StandardTestDispatcher(testScheduler),
                    microphone = MicrophoneOwnershipCoordinator(),
                )
            val finals = mutableListOf<String>()
            val job = launch { voiceIn.listen(words = true).collect { if (it is VoiceInEvent.Heard && it.final) finals += it.text } }
            runCurrent()
            awaitStarted(pipeline) { runCurrent() }
            script(pipeline, finals)
            job.cancel()
            advanceUntilIdle()
        }

    private fun TestScope.after(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `a sentence isn't sent while words of a later part are still to come`() =
        finals { pipeline, finals ->
            repeat(3) { pipeline.starts() }
            pipeline.words("Text Sam I'm late.")
            after(5_000)
            pipeline.words("Save me a seat.")
            after(5_000)
            assertEquals(emptyList<String>(), finals)
            pipeline.words("And call the bank.")
            after(1_000)
            assertEquals(listOf("Text Sam I'm late. Save me a seat. And call the bank."), finals)

            // The next turn starts from nothing.
            pipeline.starts()
            pipeline.words("Thank you.")
            after(1_000)
            assertEquals("Thank you.", finals.last())
        }

    @Test
    fun `however long the later part is, the first isn't sent alone`() =
        finals { pipeline, finals ->
            repeat(2) { pipeline.starts() }
            pipeline.words("Text Sam I'm late.")
            repeat(30) {
                after(1_000)
                pipeline.emit(SpeechEvent.PartialTranscription("and tell her ${it + 1} things", 1f))
            }
            assertEquals(emptyList<String>(), finals)
            pipeline.words("And tell her thirty things.")
            after(1_000)
            assertEquals(listOf("Text Sam I'm late. And tell her thirty things."), finals)
        }

    @Test
    fun `a part the library drops doesn't hold up the rest for ever`() =
        finals { pipeline, finals ->
            // A knock, whose empty words make the library forget the sentence that had just begun.
            repeat(2) { pipeline.starts() }
            pipeline.words("")
            after(300)
            pipeline.starts()
            pipeline.words("Save me a seat.")
            after(12_000)
            assertEquals(listOf("Save me a seat."), finals)

            // And when nothing follows, the turn still ends, once.
            repeat(2) { pipeline.starts() }
            pipeline.words("")
            after(12_000)
            assertEquals(listOf("Save me a seat.", ""), finals)

            // The one after it isn't slow because of that.
            pipeline.starts()
            pipeline.words("Thank you.")
            after(1_000)
            assertEquals("Thank you.", finals.last())
        }
}
