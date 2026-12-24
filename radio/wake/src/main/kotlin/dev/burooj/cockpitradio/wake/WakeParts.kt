package dev.burooj.cockpitradio.wake

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.voice.OwnVoice
import kotlinx.coroutines.flow.Flow
import javax.inject.Singleton

/** What happens when Radio hears its name. The app provides it. */
interface WakeTarget {
    /** Names of the bots he can talk to, each of which answers to its own name. */
    val botNames: Flow<List<String>>

    /** [name] was said. Start listening at once: the microphone is open and holds what he said next. Main thread. */
    fun woken(name: String)
}

@Module
@InstallIn(SingletonComponent::class)
object WakeModule {
    @Provides
    @Singleton
    fun settings(
        @ApplicationContext context: Context,
    ): WakeSettings = WakeSettings(context)
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface WakeParts {
    fun settings(): WakeSettings

    fun target(): WakeTarget

    fun ownVoice(): OwnVoice
}
