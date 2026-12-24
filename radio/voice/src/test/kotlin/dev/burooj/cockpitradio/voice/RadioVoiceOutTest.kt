package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioVoiceOutTest {
    private class FakeBackend(
        private val holdSpeak: CompletableDeferred<Failure?>? = null,
    ) : SpeakerBackend {
        val spoken = mutableListOf<Triple<String, String?, Float>>()
        val pcmPlayed = mutableListOf<Int>()
        val volumes = mutableListOf<Float>()
        var stops = 0

        override suspend fun speak(
            utteranceId: String,
            text: String,
            voice: String?,
            volume: Float,
            onFirstSound: () -> Unit,
            onWordsHeard: (String) -> Unit,
        ): Failure? {
            spoken += Triple(text, voice, volume)
            onFirstSound()
            val words = text.split(" ")
            if (holdSpeak != null) {
                onWordsHeard(words.take(2).joinToString(" "))
                return holdSpeak.await()
            }
            onWordsHeard(text)
            return null
        }

        override suspend fun playPcm(
            utteranceId: String,
            frame: AudioFrame,
            volume: Float,
            onFirstSound: () -> Unit,
        ): Failure? {
            pcmPlayed += frame.samples.size
            onFirstSound()
            return null
        }

        override fun setVolume(volume: Float) {
            volumes += volume
        }

        override fun stopNow() {
            stops++
            holdSpeak?.complete(null)
        }
    }

    private fun newOut(
        scope: TestScope,
        backend: SpeakerBackend,
        now: () -> Long = { 100L },
    ) = RadioVoiceOut(
        backend = backend,
        scope = scope.backgroundScope,
        clockMs = now,
    )

    @Test
    fun `say and end emits Started then Finished in FIFO order`() =
        runTest(StandardTestDispatcher()) {
            val backend = FakeBackend()
            val out = newOut(this, backend)

            out.say("r1", "Hello there.", voice = "v1")
            out.end("r1")
            out.say("r2", "Second reply.")
            out.end("r2")
            advanceUntilIdle()

            val events = out.events.take(4).toList()
            assertEquals(
                listOf(
                    VoiceOutEvent.Started("r1"),
                    VoiceOutEvent.Finished("r1"),
                    VoiceOutEvent.Started("r2"),
                    VoiceOutEvent.Finished("r2"),
                ),
                events,
            )
            assertEquals("Hello there.", backend.spoken[0].first)
            assertEquals("v1", backend.spoken[0].second)
            assertEquals("Second reply.", backend.spoken[1].first)
        }

    @Test
    fun `stop silences playing reply, returns heard words, and ignores late pieces`() =
        runTest(StandardTestDispatcher()) {
            val hold = CompletableDeferred<Failure?>()
            var clock = 1_000L
            val backend = FakeBackend(holdSpeak = hold)
            val out = newOut(this, backend, now = { clock })

            out.say("r1", "One two three four five.")
            val started = out.events.first()
            assertEquals(VoiceOutEvent.Started("r1"), started)

            clock = 1_450L
            val heard = out.stop()
            assertEquals("r1", heard?.replyId)
            assertEquals("One two", heard?.text)
            assertEquals(450L, heard?.ms)
            assertEquals(1, backend.stops)

            val stoppedEvent = out.events.first()
            assertTrue(stoppedEvent is VoiceOutEvent.Stopped)
            assertEquals(heard, (stoppedEvent as VoiceOutEvent.Stopped).heard)

            // Late pieces for the stopped reply must be ignored.
            out.say("r1", "Late piece.")
            out.end("r1")
            testScheduler.runCurrent()
            assertEquals(1, backend.spoken.size)
        }

    @Test
    fun `stop returns null when nothing is queued or playing`() =
        runTest(StandardTestDispatcher()) {
            val out = newOut(this, FakeBackend())
            assertNull(out.stop())
        }

    @Test
    fun `fade and restore adjust volume`() =
        runTest(StandardTestDispatcher()) {
            val backend = FakeBackend()
            val out = newOut(this, backend)
            out.fade()
            out.restore()
            assertEquals(listOf(RadioVoiceOut.DUCKED_VOLUME, RadioVoiceOut.FULL_VOLUME), backend.volumes)
        }

    @Test
    fun `play emits Started and Finished and returns null text on stop`() =
        runTest(StandardTestDispatcher()) {
            val backend = FakeBackend()
            val out = newOut(this, backend)
            out.play("p1", AudioFrame(ShortArray(1600), 16_000))
            out.end("p1")
            advanceUntilIdle()
            val events = out.events.take(2).toList()
            assertEquals(listOf(VoiceOutEvent.Started("p1"), VoiceOutEvent.Finished("p1")), events)
            assertEquals(listOf(1600), backend.pcmPlayed)
        }

    @Test
    fun `backend failure emits Failed event`() =
        runTest(StandardTestDispatcher()) {
            val err = Failure(Failure.Kind.NOT_FOUND, "No voice.")
            val backend = FakeBackend(holdSpeak = CompletableDeferred(err))
            val out = newOut(this, backend)

            val collected = mutableListOf<VoiceOutEvent>()
            val collector = launch { out.events.take(2).toList(collected) }

            out.say("r1", "Hello world.")
            out.end("r1")
            advanceUntilIdle()
            collector.join()

            assertEquals(VoiceOutEvent.Started("r1"), collected[0])
            assertTrue(collected[1] is VoiceOutEvent.Failed)
            assertEquals(err, (collected[1] as VoiceOutEvent.Failed).failure)
        }

    @Test
    fun `stop while the voice is still loading keeps it silent and lets Radio hear again`() =
        runTest(StandardTestDispatcher()) {
            val loading = CompletableDeferred<Unit>()
            var sounded = false
            var clock = 0L
            val own = OwnVoice { clock }
            val backend =
                object : SpeakerBackend {
                    override suspend fun speak(
                        utteranceId: String,
                        text: String,
                        voice: String?,
                        volume: Float,
                        onFirstSound: () -> Unit,
                        onWordsHeard: (String) -> Unit,
                    ): Failure? {
                        loading.await()
                        sounded = true
                        return null
                    }

                    override suspend fun playPcm(
                        utteranceId: String,
                        frame: AudioFrame,
                        volume: Float,
                        onFirstSound: () -> Unit,
                    ): Failure? = null

                    override fun setVolume(volume: Float) = Unit

                    override fun stopNow() = Unit
                }
            val out = RadioVoiceOut(backend, backgroundScope, ownVoice = own)
            out.say("r1", "This must never be heard.")
            testScheduler.runCurrent()
            assertTrue(own.audible())
            out.stop()
            testScheduler.runCurrent()
            clock = OwnVoice.ROOM_TAIL_MS
            assertEquals(false, own.audible())
            loading.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(false, sounded)
        }

    @Test
    fun `a long reply is spoken whole, in pieces Android accepts`() =
        runTest(StandardTestDispatcher()) {
            val backend = FakeBackend()
            val out = newOut(this, backend)
            val reply = (1..300).joinToString(" ") { "This is sentence number $it." }
            out.say("r1", reply)
            out.end("r1")
            assertEquals(VoiceOutEvent.Finished("r1"), out.events.take(2).toList().last())
            assertTrue(backend.spoken.size > 1)
            assertTrue(backend.spoken.all { it.first.length <= 600 && it.first.trim().endsWith(".") })
            assertEquals(reply, backend.spoken.joinToString(" ") { it.first.trim() })
            assertEquals(1_300, RadioVoiceOut.speechChunks("x".repeat(1_300)).sumOf { it.length })
        }

    @Test
    fun `Radio counts as audible while it talks and briefly after`() =
        runTest(StandardTestDispatcher()) {
            var clock = 0L
            val own = OwnVoice { clock }
            val hold = CompletableDeferred<Failure?>()
            val out = RadioVoiceOut(FakeBackend(hold), backgroundScope, ownVoice = own)
            assertEquals(false, own.audible())
            out.say("r1", "Something fairly long to say.")
            testScheduler.runCurrent()
            assertEquals(true, own.audible())
            out.stop()
            testScheduler.runCurrent()
            assertEquals(true, own.audible())
            clock = OwnVoice.ROOM_TAIL_MS
            assertEquals(false, own.audible())
        }

    @Test
    fun `a sentence that fails is reported after the ones before it are heard`() =
        runTest(StandardTestDispatcher()) {
            val heard = CompletableDeferred<Failure?>()
            val err = Failure(Failure.Kind.OTHER, "No voice.")
            val own = OwnVoice()
            val backend =
                object : SpeakerBackend {
                    override suspend fun speak(
                        utteranceId: String,
                        text: String,
                        voice: String?,
                        volume: Float,
                        onFirstSound: () -> Unit,
                        onWordsHeard: (String) -> Unit,
                    ): Failure? = if ("second" in text) err else null.also { onFirstSound() }

                    override suspend fun playPcm(
                        utteranceId: String,
                        frame: AudioFrame,
                        volume: Float,
                        onFirstSound: () -> Unit,
                    ): Failure? = null

                    override suspend fun drain(): Failure? = heard.await()

                    override fun setVolume(volume: Float) = Unit

                    override fun stopNow() = Unit
                }
            val out = RadioVoiceOut(backend, backgroundScope, ownVoice = own)
            val events = mutableListOf<VoiceOutEvent>()
            backgroundScope.launch { out.events.collect { events += it } }
            out.say("r1", "This is the first sentence.")
            testScheduler.runCurrent()
            out.say("r1", "This is the second sentence.")
            testScheduler.runCurrent()
            assertEquals(listOf<VoiceOutEvent>(VoiceOutEvent.Started("r1")), events)
            assertTrue(own.talking())
            heard.complete(null)
            testScheduler.runCurrent()
            assertEquals(err, (events.last() as VoiceOutEvent.Failed).failure)
            assertEquals(false, own.talking())
        }
}
