package dev.burooj.cockpitradio.voice

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut
import javax.inject.Singleton

/**
 * Provides [VoiceIn], [VoiceOut], and [SpeechModelStore] to the app via Hilt.
 *
 * Hosts can inject `VoiceIn` and `VoiceOut` directly, or look them up via [VoiceParts] when Hilt
 * cannot inject into a class (for example a service or debug receiver).
 */
@Module
@InstallIn(SingletonComponent::class)
object VoiceModule {
    @Provides
    @Singleton
    fun ownVoice(): OwnVoice = OwnVoice()

    @Provides
    @Singleton
    fun modelStore(): SpeechModelStore = SpeechModels.store

    @Provides
    @Singleton
    fun voiceIn(
        @ApplicationContext context: Context,
        modelStore: SpeechModelStore,
        ownVoice: OwnVoice,
    ): VoiceIn = RadioVoiceIn(context, modelStore, ownVoiceAudible = ownVoice::audible)

    @Provides
    @Singleton
    fun voiceOut(
        @ApplicationContext context: Context,
        ownVoice: OwnVoice,
    ): VoiceOut = RadioVoiceOut(context, ownVoice)
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VoiceParts {
    fun voiceIn(): VoiceIn

    fun voiceOut(): VoiceOut

    fun modelStore(): SpeechModelStore

    fun ownVoice(): OwnVoice
}
