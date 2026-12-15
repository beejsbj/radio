package dev.burooj.cockpitradio.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.test.junit4.createComposeRule
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.push.VisibleConversation
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Switching between conversations inside one screen transition (T-287), drawn the way MainActivity draws it: an
 * AnimatedContent keyed by the screen, each conversation a real ConversationScreen, the clock stepped by hand.
 * What it watches is the backend: which conversation's event stream is subscribed, and when it started and stopped.
 *
 * shortcut: the AnimatedContent below copies MainActivity's (same default key, same slide-and-fade); upgrade with a
 * test through MainActivity itself if its screen switch changes.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ConversationSwitchTest {
    @get:Rule val compose = createComposeRule()

    /** Streams stay open and quiet; [log] keeps each one's start and end, in order. */
    private class LoggingBackend : Backend {
        val log = mutableListOf<String>()
        val streaming = mutableListOf<String>()
        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true), Bot("rose", "Rose", null, null, null, false))
        override suspend fun sendText(botId: String, text: String, clientMessageId: String) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) = SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
            log += "stream $botId started"
            streaming += botId
            try {
                emit(ConversationEvent.StreamOpened(after?.seq ?: 0, botId, "e1", restarted = false))
                awaitCancellation()
            } finally {
                streaming -= botId
                log += "stream $botId stopped"
            }
        }
    }

    private val backend = LoggingBackend()
    private var screen by mutableStateOf("bot:otto")

    private fun show() {
        val store = ConversationStore(AndroidSqlDatabase.open(RuntimeEnvironment.getApplication(), "switch.db"), Dispatchers.Main.immediate)
        val model = RadioViewModel(backend, store, Outbox(store, backend))
        compose.setContent {
            RadioTheme {
                val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
                AnimatedContent(
                    targetState = screen,
                    transitionSpec = {
                        (slideInHorizontally(spatial) { it / 3 } + fadeIn(effects))
                            .togetherWith(slideOutHorizontally(spatial) { -it / 4 } + fadeOut(effects))
                    },
                    label = "screen",
                ) { shown ->
                    ConversationScreen(model, shown.removePrefix("bot:"), onCall = {}, onBack = {})
                }
            }
        }
        compose.waitForIdle()
    }

    /** Sets the target on the UI thread, then lets the main looper run what that queued. */
    private fun goTo(target: String) {
        compose.runOnUiThread { screen = target }
        compose.mainClock.advanceTimeByFrame()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }

    @Test fun `going from Otto to Rose and back to Otto before the fade ends leaves Otto syncing`() {
        show()
        compose.mainClock.autoAdvance = false

        goTo("bot:rose")
        compose.mainClock.advanceTimeBy(100)
        goTo("bot:otto")
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()

        println("T-287 stream log: ${backend.log}")
        assertEquals("only Otto's stream is open; the log: ${backend.log}", listOf("otto"), backend.streaming)
        assertEquals("otto", VisibleConversation.botId)
    }

    @Test fun `going from Otto to Rose, and on to Otto after the fade has ended, leaves Otto syncing`() {
        show()
        compose.mainClock.autoAdvance = false

        goTo("bot:rose")
        compose.mainClock.advanceTimeBy(2_000)
        goTo("bot:otto")
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()

        println("T-287 stream log (slow switch): ${backend.log}")
        assertEquals(listOf("otto"), backend.streaming)
        assertEquals("otto", VisibleConversation.botId)
    }
}
