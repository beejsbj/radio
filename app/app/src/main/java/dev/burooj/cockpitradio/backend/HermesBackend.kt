package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Hermes Agent through the cockpit plugin, contract v0, over the tailnet.
 *
 * [baseUrl] ends in `/cockpit/v0`. [deviceKey] is read on every request, so a key provisioned
 * while the app runs is used at once; it returns null when Radio has no key yet. It is only called
 * off the main thread. [log] receives what the client skipped and why; it never sees the key.
 */
class HermesBackend(
    private val baseUrl: String,
    private val deviceKey: () -> String?,
    client: OkHttpClient = OkHttpClient(),
    private val log: (String) -> Unit = {},
) : Backend {
    private val http = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        // The plugin sends a heartbeat every 15 s, so a quiet minute means a dead connection.
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override suspend fun listBots(): List<Bot> = withContext(Dispatchers.IO) {
        exchange(request("bots").get().build(), botId = null) { ContractCodec.decodeBots(it) }
    }

    override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
        sendMessage(botId, text, clientMessageId, ContractCodec.TEXT)

    override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        sendMessage(botId, transcript, clientMessageId, ContractCodec.VOICE_TURN)

    private suspend fun sendMessage(botId: String, text: String, clientMessageId: String, kind: String): SendReceipt =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeSend(text, clientMessageId, kind).toRequestBody(JSON)
            exchange(request("bots", botId, "messages").post(body).build(), botId) { ContractCodec.decodeReceipt(it) }
        }

    override suspend fun answerApproval(botId: String, approvalId: String, choice: String) =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeApprovalAnswer(choice).toRequestBody(JSON)
            exchange(request("bots", botId, "approvals", approvalId).post(body).build(), botId) { }
        }

    override suspend fun answerQuestion(botId: String, questionId: String, answer: String) =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeQuestionAnswer(answer).toRequestBody(JSON)
            exchange(request("bots", botId, "questions", questionId).post(body).build(), botId) { }
        }

    override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>) =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeQuestionAnswers(answers).toRequestBody(JSON)
            exchange(request("bots", botId, "questions", questionId).post(body).build(), botId) { }
        }

    override suspend fun history(botId: String, before: Long?, limit: Int): HistoryPage =
        withContext(Dispatchers.IO) {
            val url = url("bots", botId, "history").newBuilder()
                .addQueryParameter("limit", limit.toString())
                .apply { if (before != null) addQueryParameter("before", before.toString()) }
                .build()
            exchange(request(url).get().build(), botId) { ContractCodec.decodeHistory(it) }
        }

    override suspend fun registerPush(endpoint: String, p256dh: String, auth: String) = withContext(Dispatchers.IO) {
        val body = ContractCodec.encodePushRegistration(endpoint, p256dh, auth).toRequestBody(JSON)
        exchange(request("push").put(body).build(), botId = null) { }
    }

    override suspend fun unregisterPush() = withContext(Dispatchers.IO) {
        exchange(request("push").delete().build(), botId = null) { }
    }

    override suspend fun face(botId: String): ByteArray? = withContext(Dispatchers.IO) {
        val response = try {
            checked(http.newCall(request("bots", botId, "face").get().build()), botId)
        } catch (e: BackendException.Http) {
            if (e.status == 404) return@withContext null // this bot has no face
            throw e
        }
        response.use {
            try {
                it.body.bytes()
            } catch (e: IOException) {
                throw BackendException.Unreachable(e)
            }
        }
    }

    override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = channelFlow {
        // The call in flight, so cancelling the collector can cancel it: a read blocked waiting for
        // the next line (up to a heartbeat) or a connect to an unreachable backend ends at once.
        val inFlight = AtomicReference<Call?>(null)
        val reader = launch(Dispatchers.IO) {
            try {
                follow(botId, after, inFlight) { event -> send(event) }
            } catch (e: BackendException.Unreachable) {
                // Cancelling the call to stop the stream fails its read; that is not an error.
                ensureActive()
                throw e
            }
        }
        reader.invokeOnCompletion { cause -> if (cause == null) close() }
        awaitClose { inFlight.get()?.cancel() }
    }

    /** Opens [botId]'s stream (again from 0 after a backend restart) and hands each event to [emit]. */
    private suspend fun follow(
        botId: String,
        after: StreamCursor?,
        inFlight: AtomicReference<Call?>,
        emit: suspend (ConversationEvent) -> Unit,
    ) {
        var from = after?.seq
        var response = openStream(botId, from, inFlight)
        val epoch = response.header(EPOCH_HEADER)
        // Each bot's cursor carries the epoch its seq counts in. A different epoch means the
        // backend restarted and numbers from 1 again: the old seq would skip events, so replay
        // everything it holds instead.
        val restarted = after != null && after.seq > 0 && epoch != null && epoch != after.epoch
        if (restarted) {
            response.close()
            from = 0
            response = openStream(botId, 0, inFlight)
        }
        emit(ConversationEvent.StreamOpened(from ?: 0, botId, epoch, restarted))
        response.use {
            val source = it.body.source()
            val parser = SseParser()
            while (true) {
                val line = try {
                    source.readUtf8Line()
                } catch (e: IOException) {
                    throw BackendException.Unreachable(e)
                } ?: break
                val frame = parser.feed(line) ?: continue
                decode(botId, frame)?.let { event -> emit(event) }
            }
        }
    }

    /**
     * One frame as an event. A frame the app can't read is skipped rather than ending the stream,
     * because reconnecting would replay the same frame forever; when its id is a seq it still
     * counts, as an [ConversationEvent.Unknown], so the next reconnect starts after it.
     */
    private fun decode(botId: String, frame: SseParser.Frame): ConversationEvent? =
        try {
            ContractCodec.decodeEvent(frame.data)
        } catch (e: IllegalArgumentException) {
            skipped(botId, frame, e)
        } catch (e: IllegalStateException) {
            skipped(botId, frame, e)
        }

    private fun skipped(botId: String, frame: SseParser.Frame, e: Exception): ConversationEvent? {
        log("skipped an unreadable ${frame.event ?: "event"} frame (id ${frame.id}) on $botId's stream: ${e.message}")
        return frame.id?.toLongOrNull()?.let { ConversationEvent.Unknown(it, botId, frame.event ?: "unreadable") }
    }

    private fun openStream(botId: String, after: Long?, inFlight: AtomicReference<Call?>): Response {
        val url = url("bots", botId, "events").newBuilder()
            .apply { if (after != null) addQueryParameter("after", after.toString()) }
            .build()
        val call = http.newCall(request(url).header("Accept", "text/event-stream").get().build())
        inFlight.set(call)
        return checked(call, botId)
    }

    private fun url(vararg segments: String): HttpUrl =
        baseUrl.toHttpUrl().newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    private fun request(vararg segments: String): Request.Builder = request(url(*segments))

    private fun request(url: HttpUrl): Request.Builder {
        val key = deviceKey() ?: throw BackendException.NoKey()
        return Request.Builder().url(url).header("Authorization", "Bearer $key")
    }

    /** Runs a short request and reads its whole body with [read]. */
    private fun <T> exchange(request: Request, botId: String?, read: (String) -> T): T =
        checked(http.newCall(request), botId).use {
            val body = try {
                it.body.string()
            } catch (e: IOException) {
                throw BackendException.Unreachable(e)
            }
            try {
                read(body)
            } catch (e: Exception) {
                // Not JSON, or JSON without the fields the contract promises: say so, rather than let a
                // decoder's exception escape to callers that only expect BackendException.
                throw BackendException.BadAnswer(e)
            }
        }

    /** The response when it succeeded; otherwise the contract's error, as a [BackendException]. */
    private fun checked(call: Call, botId: String?): Response {
        val response = try {
            call.execute()
        } catch (e: IOException) {
            throw BackendException.Unreachable(e)
        }
        if (response.isSuccessful) return response
        val body = try {
            response.use { it.body.string() }
        } catch (e: IOException) {
            ""
        }
        val code = ContractCodec.errorCode(body)
        throw when {
            response.code == 401 -> BackendException.Unauthorized()
            code == "unknown_bot" -> BackendException.UnknownBot(botId ?: "?")
            code == "bot_not_routed" -> BackendException.NotRouted(botId ?: "?")
            code == "not_permitted" -> BackendException.NotPermitted(
                ContractCodec.errorMessage(body) ?: "Hermes Agent doesn't take this answer from Radio.",
            )
            else -> BackendException.Http(
                response.code,
                ContractCodec.errorMessage(body) ?: "The backend answered ${response.code} ${code ?: ""}".trim(),
            )
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val EPOCH_HEADER = "X-Cockpit-Epoch"
    }
}
