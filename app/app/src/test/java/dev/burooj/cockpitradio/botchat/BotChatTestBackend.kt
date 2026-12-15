package dev.burooj.cockpitradio.botchat

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.BotChatEvent
import dev.burooj.cockpitradio.backend.BotChatPage
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

/** A backend with only a Bot Chat: [sendResults] answers each send in turn, [events] is the stream. */
class BotChatTestBackend : Backend {
    val sent = mutableListOf<Triple<String, String, String>>()
    val sendResults = ArrayDeque<BackendException?>()
    var page = BotChatPage("otto", "botchat-a", emptyList(), null)
    /** The stream each [botChatEvents] call reads; replace it to model a reconnect. */
    var events = Channel<BotChatEvent>(Channel.UNLIMITED)
    val streamRequests = mutableListOf<StreamCursor?>()
    /** Streams being read right now: one while a screen follows, none once it stops. */
    var openStreams = 0
    /** How long a stream takes to close once cancelled, as a real connection's teardown does. */
    var closeDelayMs = 0L
    var historyReads = 0

    override suspend fun botChatHistory(botId: String, before: Long?, limit: Int): BotChatPage {
        historyReads++
        return page
    }

    override fun botChatEvents(botId: String, after: StreamCursor?): Flow<BotChatEvent> = flow {
        streamRequests += after
        val stream = events
        openStreams++
        try {
            for (event in stream) emit(event)
        } finally {
            if (closeDelayMs > 0) withContext(NonCancellable) { delay(closeDelayMs) }
            openStreams--
        }
    }

    override suspend fun sendBotChat(botId: String, text: String, clientMessageId: String): SendReceipt {
        sent += Triple(botId, text, clientMessageId)
        sendResults.removeFirstOrNull()?.let { throw it }
        return SendReceipt(botId, clientMessageId, clientMessageId)
    }

    override suspend fun listBots(): List<Bot> = emptyList()
    override suspend fun sendText(botId: String, text: String, clientMessageId: String) = error("not the Radio conversation")
    override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?) = error("unused")
    override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = emptyFlow()
    override suspend fun history(botId: String, before: Long?, limit: Int) = HistoryPage(botId, emptyList(), null)
    override suspend fun answerApproval(botId: String, approvalId: String, choice: String) = Unit
    override suspend fun answerQuestion(botId: String, questionId: String, answer: String) = Unit
    override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) = Unit
}
