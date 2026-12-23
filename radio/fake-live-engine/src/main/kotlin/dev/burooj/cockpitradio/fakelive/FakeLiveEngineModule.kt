package dev.burooj.cockpitradio.fakelive

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.DataCollector
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.Worker
import dev.burooj.cockpitradio.contract.fakes.FakeCollector
import dev.burooj.cockpitradio.contract.fakes.FakeEngine
import dev.burooj.cockpitradio.contract.fakes.FakeWorker
import javax.inject.Singleton

/** Registers an engine that streams sound both ways, a worker and a data collector. */
@Module
@InstallIn(SingletonComponent::class)
object FakeLiveEngineModule {
    @Provides
    @Singleton
    @IntoSet
    fun engine(): Engine =
        FakeEngine(id = "fake-live", label = "Fake live", audio = AudioUse.STREAMS, costsMoney = true) { input ->
            when (input) {
                // Silence of the same length: the microphone's own sound would howl on a real speaker.
                is Input.Audio ->
                    emit(
                        EngineEvent.ReplyAudio(
                            "silence",
                            AudioFrame(ShortArray(input.frame.samples.size), input.frame.sampleRate),
                        ),
                    )

                is Input.Words -> if (input.final) reply("You said: ${input.text}", aloud = false)

                is Input.SpeechStarted -> Unit
            }
        }

    @Provides
    @Singleton
    @IntoSet
    fun worker(): Worker = FakeWorker()

    @Provides
    @Singleton
    @IntoSet
    fun collector(): DataCollector = FakeCollector()
}
