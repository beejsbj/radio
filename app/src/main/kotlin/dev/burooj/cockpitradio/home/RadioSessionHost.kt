package dev.burooj.cockpitradio.home

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.command.AndroidHeadsetMonitor
import dev.burooj.cockpitradio.command.CommandForegroundService
import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Engine
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceOut
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-scoped owner of [RadioHomeController] so conversations and Command mode sessions survive
 * opening other apps or closing the home screen activity.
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
        voiceOut: Optional<VoiceOut>,
        headset: AndroidHeadsetMonitor,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val commandEngine = engines.filterIsInstance<dev.burooj.cockpitradio.command.CommandEngine>().firstOrNull()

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
                onReplySpeechFinished = { replyId -> commandEngine?.notifyReplySpeechFinished(replyId) },
                onlyHeHears = { headset.connected.value },
            )

        val uiState: StateFlow<RadioUiState> = controller.uiState

        init {
            CommandForegroundService.onStopRequested = {
                endSession()
            }
            scope.launch {
                controller.uiState.collect { state ->
                    val shouldRun = state.sessionOpen && state.selectedModeId == MODE_COMMAND_ID
                    if (shouldRun) {
                        val label = state.doing ?: state.selectedMode?.statusText ?: "Command mode active"
                        // Android can still refuse it after start() returned, so ask the service and not a flag kept here
                        if (!CommandForegroundService.isUp) CommandForegroundService.start(context, label)
                    } else {
                        CommandForegroundService.stop(context)
                    }
                }
            }
        }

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

        fun endSession() {
            controller.endSession()
            CommandForegroundService.stop(context)
        }
    }
