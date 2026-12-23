package dev.burooj.cockpitradio.home

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut

/** Lets VoiceIn and VoiceOut be absent until the voice module (#111) is linked in. */
@Module
@InstallIn(SingletonComponent::class)
interface OptionalVoiceModule {
    @BindsOptionalOf
    fun voiceIn(): VoiceIn

    @BindsOptionalOf
    fun voiceOut(): VoiceOut
}
