package dev.burooj.cockpitradio.command

import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.contract.Worker
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CommandModule {
    @Provides
    @Singleton
    fun touchArbiter(): TouchArbiter =
        TouchArbiter(nowNs = { SystemClock.elapsedRealtimeNanos() }).also {
            CommandTouchHook.arbiter = it
        }

    @Provides
    @Singleton
    fun providerChain(settings: CommandSettings): ProviderChain =
        ProviderChain(ProviderChain.defaultProviders(settings::current), settings::current)

    @Provides
    @Singleton
    fun commandEngine(
        tools: PhoneTools,
        questions: Questions,
        providers: ProviderChain,
        arbiter: TouchArbiter,
        headset: AndroidHeadsetMonitor,
        deviceActions: AndroidDeviceActions,
        settings: CommandSettings,
        voiceOut: Optional<VoiceOut>,
    ): CommandEngine {
        val stopHook =
            object : SpeechStopHook {
                override fun stopNow() {
                    voiceOut.orElse(null)?.stop()
                }
            }
        return CommandEngine(
            toolsProvider = { tools },
            questionsProvider = { questions },
            providers = providers,
            touchArbiter = arbiter,
            headsetState = headset,
            deviceActions = deviceActions,
            configProvider = settings::current,
            speechStopHook = stopHook,
        )
    }

    @Provides
    @Singleton
    @IntoSet
    fun engine(commandEngine: CommandEngine): Engine = commandEngine

    @Provides
    @Singleton
    @IntoSet
    fun worker(commandEngine: CommandEngine): Worker = commandEngine
}
