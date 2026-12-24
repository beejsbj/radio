package dev.burooj.cockpitradio.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut
import java.io.File
import javax.inject.Singleton
import kotlin.math.pow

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
    fun ownVoice(
        @ApplicationContext context: Context,
    ): OwnVoice =
        OwnVoice().apply {
            val audio = context.getSystemService(AudioManager::class.java)
            sound.phoneVolume = {
                val db =
                    audio.getStreamVolumeDb(
                        AudioManager.STREAM_MUSIC,
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    )
                // Near 1 at a normal volume.
                if (db.isFinite()) 10f.pow((db + NORMAL_VOLUME_DB) / 20f).coerceIn(0.01f, 10f) else 0f
            }
        }

    @Provides
    @Singleton
    fun sounds(ownVoice: OwnVoice): Sounds = Sounds(ownVoice)

    private const val NORMAL_VOLUME_DB = 18f

    @Provides
    @Singleton
    fun modelStore(): SpeechModelStore = SpeechModels.store

    @Provides
    @Singleton
    fun voiceIn(
        @ApplicationContext context: Context,
        modelStore: SpeechModelStore,
        ownVoice: OwnVoice,
        voiceChecks: VoiceChecks,
    ): VoiceIn =
        RadioVoiceIn(
            context,
            modelStore,
            onTurnStats = { LastTurns.add(it) },
            ownVoice = ownVoice,
            echoPathFile = File(context.noBackupFilesDir, "echo-path"),
            hisVoice = voiceChecks,
        )

    @Provides
    @Singleton
    fun hisVoice(
        @ApplicationContext context: Context,
    ): HisVoice = HisVoice(File(context.noBackupFilesDir, "his-voice"))

    @Provides
    @Singleton
    fun voicePrintSource(
        @ApplicationContext context: Context,
    ): VoicePrintSource = PhoneVoicePrintSource(context)

    @Provides
    @Singleton
    fun voiceChecks(
        hisVoice: HisVoice,
        source: VoicePrintSource,
    ): VoiceChecks = VoiceChecks(hisVoice, source)

    @Provides
    @Singleton
    fun voiceOut(
        @ApplicationContext context: Context,
        ownVoice: OwnVoice,
    ): VoiceOut = RadioVoiceOut(context, ownVoice)
}

/** Timings of his last two turns, for the "that felt off" mark: the last one is the complaint itself. No words. */
object LastTurns {
    private var last: RadioVoiceIn.TurnStats? = null

    @get:Synchronized
    var beforeLast: RadioVoiceIn.TurnStats? = null
        private set

    @Synchronized
    internal fun add(stats: RadioVoiceIn.TurnStats) {
        beforeLast = last
        last = stats
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VoiceParts {
    fun voiceIn(): VoiceIn

    fun voiceOut(): VoiceOut

    fun modelStore(): SpeechModelStore

    fun ownVoice(): OwnVoice

    fun sounds(): Sounds
}
