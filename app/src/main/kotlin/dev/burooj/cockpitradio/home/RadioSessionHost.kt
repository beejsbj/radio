package dev.burooj.cockpitradio.home

import android.content.Context
import com.danielealbano.androidremotecontrolmcp.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.AudioUse
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.voice.LastTurns
import dev.burooj.cockpitradio.voice.MicrophoneOwnership
import dev.burooj.cockpitradio.voice.Sound
import dev.burooj.cockpitradio.voice.Sounds
import dev.burooj.cockpitradio.voice.VoiceService
import dev.burooj.cockpitradio.wake.WakeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-scoped owner of [RadioHomeController], so a conversation can start with Radio closed and outlives the screen.
 *
 * It has the same shape as the one in #113, which adds Command mode's own service to it.
 */
@Singleton
class RadioSessionHost
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        engines: Set<@JvmSuppressWildcards Engine>,
        tools: PhoneTools,
        questions: Questions,
        voiceIn: Optional<VoiceIn>,
        private val voiceOut: Optional<VoiceOut>,
        private val sounds: Sounds,
        private val wake: WakeSettings,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val controller =
            RadioHomeController(
                engines = engines,
                tools = tools,
                questions = questions,
                voiceIn = voiceIn.orElse(null),
                voiceOut = voiceOut.orElse(null),
                store = ConversationStore(File(context.noBackupFilesDir, "radio-conversation.json")),
                prefs = SharedPrefsEnginePrefs(context),
                scope = scope,
                onFeltOff = ::markFeltOff,
            )

        private val marks by lazy { FeltOffMarks(File(context.noBackupFilesDir, "felt-off.jsonl")) }

        val uiState: StateFlow<RadioUiState> = controller.uiState

        private val conversationSounds = ConversationSounds(scope, controller.uiState, sounds::play)

        init {
            // An engine that opens the microphone itself must find it free of wake listening.
            val opensMicrophone = engines.filter { it.audio == AudioUse.OWNS_DEVICE }.map { it.id }.toSet()
            scope.launch {
                VoiceService.asks.collect { ask ->
                    when (ask) {
                        VoiceService.Ask.STOP -> controller.endSession()
                        VoiceService.Ask.APP_CLOSED -> controller.appClosed()
                    }
                }
            }
            scope.launch {
                var reservation: Any? = null
                controller.uiState.map { it.sessionOpen && it.selectedModeId in opensMicrophone }.distinctUntilChanged().collect { open ->
                    reservation?.let(MicrophoneOwnership::endVoiceSession)
                    reservation = if (open) MicrophoneOwnership.beginVoiceSession() else null
                }
            }
        }

        fun selectMode(modeId: String) = controller.selectMode(modeId)

        fun selectBot(botId: String) = controller.selectBot(botId)

        fun onTalkTapped() = controller.onTalkTapped()

        /** He said "Hey [name]". */
        fun startByName(name: String) {
            conversationSounds.calledByName = true
            val problem = controller.startByName(name) ?: return
            conversationSounds.calledByName = false
            voiceOut.ifPresent {
                val id = "wake-${System.nanoTime()}"
                it.say(id, problem)
                it.end(id)
            }
        }

        private fun markFeltOff(
            kind: FeltOff.Kind,
            state: RadioUiState,
            answerWaitMs: Long?,
        ) {
            val turn = LastTurns.beforeLast
            val mark =
                FeltOffMark(
                    atMs = System.currentTimeMillis(),
                    kind = kind,
                    build = BuildConfig.VERSION_NAME,
                    modeId = state.selectedModeId,
                    phase = state.phase.name,
                    settings = mapOf("listensForName" to wake.whenToListen.value.name),
                    turnWaitMs = turn?.lastWordToFinalMs,
                    turnReason = turn?.commitReason?.name,
                    turnPauses = turn?.pauseCount,
                    answerWaitMs = answerWaitMs,
                )
            sounds.play(if (marks.add(mark).isSuccess) Sound.DONE else Sound.FAILED)
        }

        fun sendTyped(text: String) = controller.sendTyped(text)

        fun answerQuestion(
            questionId: String,
            answer: Answer,
        ) {
            controller.answerQuestion(questionId, answer)
        }

        fun toggleMute() = controller.toggleMute()

        fun interrupt() = controller.interrupt()

        fun endSession() = controller.endSession()
    }
