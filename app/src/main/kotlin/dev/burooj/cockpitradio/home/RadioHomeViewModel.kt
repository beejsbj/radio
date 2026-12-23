package dev.burooj.cockpitradio.home

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.burooj.cockpitradio.contract.Answer
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Thin UI adapter over the app-scoped [RadioSessionHost] so Command mode outlives the activity. */
@HiltViewModel
class RadioHomeViewModel
    @Inject
    constructor(
        private val host: RadioSessionHost,
    ) : ViewModel() {
        val uiState: StateFlow<RadioUiState> = host.uiState

        fun selectMode(modeId: String) = host.selectMode(modeId)

        fun selectBot(botId: String) = host.selectBot(botId)

        fun onTalkTapped() = host.onTalkTapped()

        fun sendTyped(text: String) = host.sendTyped(text)

        fun answerQuestion(
            questionId: String,
            answer: Answer,
        ) {
            host.answerQuestion(questionId, answer)
        }

        fun toggleMute() = host.toggleMute()

        fun interrupt() = host.interrupt()

        fun endSession() = host.endSession()
    }
