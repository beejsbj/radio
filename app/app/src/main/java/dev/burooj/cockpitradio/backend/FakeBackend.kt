package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A backend that keeps contract v0 using its fixtures (contract/fixtures/v0: scripted by the
 * cockpit plugin's tests, or captured from the live plugin): the bot list, and one stream that
 * plays back on every connection, after [ConversationEvent.StreamOpened]. It goes through the same [ContractCodec] and [SseParser] as [HermesBackend],
 * so a fixture the app can't read fails here first.
 */
class FakeBackend(
    private val botsJson: String,
    private val recordedStream: String,
    private val epoch: String = "fixture",
) : Backend {
    val sent = mutableListOf<Triple<String, String, String>>()
    val voiceTurns = mutableListOf<Triple<String, String, String>>()

    override suspend fun listBots(): List<Bot> = ContractCodec.decodeBots(botsJson)

    override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt {
        if (listBots().none { it.id == botId }) throw BackendException.UnknownBot(botId)
        sent += Triple(botId, text, clientMessageId)
        return SendReceipt(botId, clientMessageId, clientMessageId)
    }

    override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
        if (listBots().none { it.id == botId }) throw BackendException.UnknownBot(botId)
        voiceTurns += Triple(botId, transcript, clientMessageId)
        return SendReceipt(botId, clientMessageId, clientMessageId)
    }

    override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
        val restarted = after != null && after.seq > 0 && after.epoch != epoch
        val from = if (restarted) 0 else after?.seq
        emit(ConversationEvent.StreamOpened(from ?: 0, botId, epoch, restarted))
        SseParser.parseAll(recordedStream)
            .map { ContractCodec.decodeEvent(it.data) }
            .filter { it.botId == botId && (from == null || it.seq > from) }
            .forEach { emit(it) }
    }

    companion object {
        /** Loads the fixtures from the classpath (they are test resources). */
        fun fromFixtures(
            stream: String = "stream-otto-reply.sse",
            loader: ClassLoader = FakeBackend::class.java.classLoader!!,
        ): FakeBackend {
            fun read(name: String) = loader.getResourceAsStream("v0/$name")!!.bufferedReader().readText()
            return FakeBackend(read("bots.json"), read(stream))
        }
    }
}
