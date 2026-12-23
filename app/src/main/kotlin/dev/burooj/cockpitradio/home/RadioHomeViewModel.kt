package dev.burooj.cockpitradio.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Optional
import javax.inject.Inject

@HiltViewModel
class RadioHomeViewModel
    @Inject
    constructor(
        @ApplicationContext context: Context,
        engines: Set<@JvmSuppressWildcards Engine>,
        tools: PhoneTools,
        questions: Questions,
        voiceIn: Optional<VoiceIn>,
        voiceOut: Optional<VoiceOut>,
    ) : ViewModel() {
        private val controller =
            RadioHomeController(
                engines = engines,
                tools = tools,
                questions = questions,
                voiceIn = voiceIn.orElse(null),
                voiceOut = voiceOut.orElse(null),
                store = ConversationStore(File(context.noBackupFilesDir, "radio-conversation.json")),
                prefs = SharedPrefsEnginePrefs(context),
                scope = viewModelScope,
            )

        val uiState: StateFlow<RadioUiState> = controller.uiState

        fun selectMode(modeId: String) = controller.selectMode(modeId)

        fun selectBot(botId: String) = controller.selectBot(botId)

        fun onTalkTapped() = controller.onTalkTapped()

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

        override fun onCleared() {
            controller.clear()
            super.onCleared()
        }
    }
