package dev.burooj.cockpitradio.command

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.tools.AskFirst
import dev.burooj.cockpitradio.tools.RiskyWords
import dev.burooj.cockpitradio.contract.Worker
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CommandModule {
    @Provides
    @Singleton
    fun touchArbiter(
        @ApplicationContext context: Context,
        questions: Questions,
    ): TouchArbiter =
        TouchArbiter(
            nowNs = { SystemClock.elapsedRealtimeNanos() },
            // A4: Ignore touches while a question is open or when Radio's own window is in front.
            shouldIgnoreTouch = {
                questions.current.value != null ||
                    CommandTouchHook.currentPackageProvider?.invoke() == context.packageName
            },
        ).also {
            CommandTouchHook.attachArbiter(it)
        }

    @Provides
    @Singleton
    fun providerChain(settings: CommandSettings): ProviderChain =
        ProviderChain(ProviderChain.defaultProviders(settings::current), settings::current)

    @Provides
    @Singleton
    fun feedbackCue(): FeedbackCue = CuePlayer()

    @Provides
    @Singleton
    fun commandEngine(
        tools: Provider<PhoneTools>,
        questions: Questions,
        providers: ProviderChain,
        arbiter: TouchArbiter,
        headset: AndroidHeadsetMonitor,
        deviceActions: AndroidDeviceActions,
        settings: CommandSettings,
        feedbackCue: FeedbackCue,
        voiceOut: Provider<Optional<VoiceOut>>,
        @ApplicationContext context: Context,
    ): CommandEngine {
        val stopHook =
            object : SpeechStopHook {
                override fun stopNow() {
                    voiceOut.get().orElse(null)?.stop()
                }
            }
        val askFirst = lazy { AskFirst(context) }
        return CommandEngine(
            toolsProvider = { tools.get() },
            questionsProvider = { questions },
            providers = providers,
            touchArbiter = arbiter,
            headsetState = headset,
            deviceActions = deviceActions,
            configProvider = settings::current,
            speechStopHook = stopHook,
            feedbackCue = feedbackCue,
            phoneAsks = { askFirst.value.on && RiskyWords.inLabel(it) },
            launchable = {
                val withIcon = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                context.packageManager.queryIntentActivities(withIcon, 0).map { it.activityInfo.packageName }.toSet()
            },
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
