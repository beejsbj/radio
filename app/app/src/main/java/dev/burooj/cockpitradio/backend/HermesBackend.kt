package dev.burooj.cockpitradio.backend

import dev.burooj.cockpitradio.update.AppBuild
import dev.burooj.cockpitradio.update.UpdateSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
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
    private val transcriptKey: () -> String? = deviceKey,
    private val log: (String) -> Unit = {},
) : Backend, UpdateSource {
    private val http = client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        // The plugin sends a heartbeat every 15 s, so a quiet minute means a dead connection.
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // A read that can be given up on (the call's voice lookup does, after 3 s): the network call is
    // cancelled with the coroutine, so the caller isn't held until the request's own timeout. All of it,
    // reading the device key (SharedPreferences, the keystore) and closing the call included, is on IO:
    // the caller may be the main thread.
    override suspend fun listBots(): List<Bot> = withContext(Dispatchers.IO) {
        val call = http.newCall(request("bots").get().build())
        coroutineScope {
            val read = async {
                try {
                    exchange(call, botId = null) { ContractCodec.decodeBots(it) }
                } catch (e: BackendException) {
                    // A call closed on purpose fails as "unreachable"; that is the caller's cancellation, not news.
                    if (call.isCanceled()) throw CancellationException("bot list given up on").apply { initCause(e) }
                    throw e
                }
            }
            try {
                read.await()
            } catch (e: CancellationException) {
                // The blocking read can't see the cancellation; closing its call is what ends it.
                call.cancel()
                throw e
            }
        }
    }

    override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
        sendMessage(botId, text, clientMessageId, ContractCodec.TEXT)

    override suspend fun sendMessage(
        botId: String, text: String, clientMessageId: String, attachments: List<OutgoingAttachment>,
    ): SendReceipt {
        if (attachments.isEmpty()) return sendText(botId, text, clientMessageId)
        return withContext(Dispatchers.IO) {
            // The same fields as the JSON body, as form parts, and each file as an `attachment` part
            // (contract: POST /bots/{bot}/messages with multipart/form-data). The file's own name is
            // only a label the backend shows back; it never becomes a path there.
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("client_message_id", clientMessageId)
                .apply { if (text.isNotEmpty()) addFormDataPart("text", text) }
                .apply {
                    attachments.forEach { a ->
                        addFormDataPart("attachment", a.name, a.file.asRequestBody(a.type.toMediaTypeOrNull()))
                    }
                }
                .build()
            exchange(request("bots", botId, "messages").post(form).build(), botId) { ContractCodec.decodeReceipt(it) }
        }
    }

    override suspend fun attachment(botId: String, attachmentId: String): ByteArray? = withContext(Dispatchers.IO) {
        val response = try {
            checked(http.newCall(request("bots", botId, "attachments", attachmentId).get().build()), botId)
        } catch (e: BackendException.Http) {
            if (e.status == 404) return@withContext null // no longer kept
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

    override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        checkNotNull(sendOnce(botId, transcript, clientMessageId) { true })

    override suspend fun sendCorrection(
        botId: String, transcript: String, clientMessageId: String, admit: suspend () -> Boolean,
    ): SendReceipt? = sendOnce(botId, transcript, clientMessageId, admit)

    private suspend fun sendOnce(
        botId: String, transcript: String, clientMessageId: String, admit: suspend () -> Boolean,
    ): SendReceipt? =
        withContext(Dispatchers.IO) {
            // A 503 can follow delivery (T-382). Even Retry-After: 0 must not replay a call turn.
            // Typed messages and voice messages still use the outbox's separate send path.
            val bytes = ContractCodec.encodeSend(transcript, clientMessageId, ContractCodec.VOICE_TURN).toByteArray()
            val body = object : RequestBody() {
                override fun contentType() = JSON
                override fun contentLength() = bytes.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
            }
            val call = http.newCall(request("bots", botId, "messages").post(body).build())
            if (!admit()) return@withContext null
            exchange(call, botId) { ContractCodec.decodeReceipt(it) }
        }

    override suspend fun sendVoiceMessage(botId: String, transcript: String, clientMessageId: String): SendReceipt =
        sendMessage(botId, transcript, clientMessageId, ContractCodec.VOICE_MESSAGE)

    private suspend fun sendMessage(botId: String, text: String, clientMessageId: String, kind: String): SendReceipt =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeSend(text, clientMessageId, kind).toRequestBody(JSON)
            exchange(request("bots", botId, "messages").post(body).build(), botId) { ContractCodec.decodeReceipt(it) }
        }

    override suspend fun stopTurn(botId: String, turnId: String): TurnStop =
        withContext(Dispatchers.IO) {
            exchange(request("bots", botId, "turns", turnId, "stop").post("".toRequestBody(null)).build(), botId) {
                ContractCodec.decodeTurnStop(it)
            }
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

    /** The newest published Radio build; null when the plugin has none (404 `no_app_build`). */
    override suspend fun latestBuild(): AppBuild? = withContext(Dispatchers.IO) {
        try {
            exchange(request("app", "latest").get().build(), botId = null) { ContractCodec.decodeBuild(it) }
        } catch (e: BackendException.Http) {
            if (e.status == 404) null else throw e
        }
    }

    override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit): Unit =
        withContext(Dispatchers.IO) {
            val call = http.newCall(request("app", "apk").get().build())
            coroutineScope {
                // A blocking read doesn't see a coroutine's cancellation, and a server that keeps sending would
                // keep it going for the whole transfer. This watcher is cancelled with the download, and cuts the
                // connection when it is: the read then fails at once and the loop below ends.
                val watcher = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                try {
                    checked(call, botId = null).use { response ->
                        val source = response.body.source()
                        val buffer = ByteArray(1 shl 16)
                        var total = 0L
                        // Past the published size is already wrong, so stop one byte over rather than let a
                        // misbehaving server fill the phone; the caller sees the size is wrong and says so.
                        val limit = build.size + 1
                        // A failed read is the network (BackendException); a failed write is the phone's
                        // storage, and surfaces as the IOException it is, for the caller to say so.
                        into.outputStream().use { out ->
                            while (total < limit) {
                                ensureActive()
                                val n = try {
                                    source.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
                                } catch (e: IOException) {
                                    // Cancelling the call to stop the download fails its read; that is not an error.
                                    ensureActive()
                                    throw BackendException.Unreachable(e)
                                }
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                total += n
                                onProgress(total)
                            }
                        }
                    }
                } finally {
                    watcher.cancel()
                }
            }
        }

    override suspend fun registerPush(endpoint: String, p256dh: String, auth: String) = withContext(Dispatchers.IO) {
        val body = ContractCodec.encodePushRegistration(endpoint, p256dh, auth).toRequestBody(JSON)
        exchange(request("push").put(body).build(), botId = null) { }
    }

    override suspend fun unregisterPush() = withContext(Dispatchers.IO) {
        exchange(request("push").delete().build(), botId = null) { }
    }

    override suspend fun judgeAddressed(transcript: String, currentBotId: String): Addressing =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeJudgeAddressed(transcript, currentBotId).toRequestBody(JSON)
            // A call waits on this answer, so it gives up quickly; the phone's rules answer instead.
            val call = http.newCall(request("judge", "addressed").post(body).build())
                .apply { timeout().timeout(JUDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            exchange(call, currentBotId) { ContractCodec.decodeJudgeAddressed(it) }
        }

    // Never follow a redirect with feedback, or let the HTTP client replay a words request.
    private val feedbackHttp by lazy {
        http.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS).build()
    }

    private fun postMetadata(record: FeedbackRecord): Boolean {
        require(record !is FeedbackRecord.Marker || record.transcript.isEmpty())
        // Check before reading the key. Plain HTTP is for the configured tailnet address
        // (or a local test server), never an arbitrary host from a misconfigured build.
        val endpoint = baseUrl.toHttpUrl()
        val host = endpoint.host
        val address = host.split('.')
        val tailnet = address.size == 4 && address[0] == "100" && (address[1].toIntOrNull() ?: -1) in 64..127 &&
            address.all { (it.toIntOrNull() ?: -1) in 0..255 }
        if (!endpoint.isHttps && !tailnet && host !in setOf("localhost", "127.0.0.1", "::1"))
            throw BackendException.NotPermitted("Feedback requires a private connection.")
        val body = FeedbackCodec.encode(record).toRequestBody(JSON)
        return exchange(feedbackHttp.newCall(request("feedback").post(body).build()), null) {
            FeedbackCodec.receipt(it, record)
        }
    }

    override suspend fun sendFeedback(record: FeedbackRecord) = withContext(Dispatchers.IO) {
        postMetadata(record)
        Unit
    }

    override suspend fun attachFeedbackWords(
        marker: FeedbackRecord.Marker, onMarkerReceived: suspend () -> Unit,
    ) = withContext(Dispatchers.IO) {
        val supported = try {
            postMetadata(marker.copy(transcript = emptyList()))
        } catch (_: BackendException) {
            // Nothing with words has left the phone. Only a lost answer on the next POST is uncertain.
            throw BackendException.NotPermitted("Could not confirm this mark.")
        }
        onMarkerReceived()
        if (!supported) throw BackendException.Http(404, "This plugin cannot attach words.")
        // A 503 with Retry-After: 0 can prompt an HTTP follow-up even with connection retries off.
        val payload = FeedbackCodec.encodeWords(marker).encodeToByteArray()
        val body = object : RequestBody() {
            override fun contentType() = JSON
            override fun contentLength() = payload.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(payload) }
        }
        val call = feedbackHttp.newCall(request("feedback", "words").post(body).build())
        exchange(call, null) { FeedbackCodec.receipt(it, marker, words = true) }
        Unit
    }

    override suspend fun liveCredential(botId: String): LiveCredential = withContext(Dispatchers.IO) {
        val body = LiveCodec.encodeCredentialRequest(botId).toRequestBody(JSON)
        val call = http.newCall(request("live", "credential").post(body).build())
        coroutineScope {
            val read = async { readCredential(call) }
            try {
                read.await()
            } catch (e: CancellationException) {
                // The call gave up (its 4 s, or End): the blocking read can't see that, so closing the request is
                // what ends it (PR #36 round 2).
                call.cancel()
                throw e
            }
        }
    }

    private fun readCredential(call: Call): LiveCredential {
        fun unreachable(e: IOException): Nothing {
            if (call.isCanceled()) throw CancellationException("credential given up on").apply { initCause(e) }
            throw LiveUnavailable(LiveUnavailableReason.Network)
        }
        val response = try {
            call.execute()
        } catch (e: IOException) {
            unreachable(e)
        }
        return response.use {
            val text = try {
                it.body.string()
            } catch (e: IOException) {
                unreachable(e)
            }
            if (!it.isSuccessful) {
                if (it.code == 401) throw BackendException.Unauthorized()
                // A backend from before live mode has no such route: it is off, not unreachable. Too many credentials
                // asked for at once is a limit, like the provider's.
                val fallback = when (it.code) {
                    404 -> LiveUnavailableReason.Off
                    429 -> LiveUnavailableReason.Quota
                    else -> LiveUnavailableReason.Network
                }
                throw LiveUnavailable(LiveCodec.refusal(text) ?: fallback)
            }
            try {
                LiveCodec.decodeCredential(text)
            } catch (e: Exception) {
                throw BackendException.BadAnswer(e)
            }
        }
    }

    // Only the call engine can permit a second append. A redirect or an HTTP follow-up must never do it.
    private val transcriptHttp by lazy {
        http.newBuilder().followRedirects(false).retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()
    }

    override suspend fun keepLiveExchange(exchangeId: String, lines: List<LiveLine>): Unit = withContext(Dispatchers.IO) {
        val bytes = LiveCodec.encodeTranscript(exchangeId, lines).encodeToByteArray()
        val body = object : RequestBody() {
            override fun contentType() = JSON
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true // Also blocks a 503 with Retry-After: 0.
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }
        val call = transcriptHttp.newCall(request(url("live", "transcript"), transcriptKey).post(body).build())
        ensureActive()
        checked(call, null).use { response ->
            val receipt = try {
                response.body.string()
            } catch (e: IOException) {
                throw BackendException.Unreachable(e)
            }
            if (response.code != 202 || !LiveCodec.confirmsAppend(receipt, exchangeId, lines.size)) {
                throw BackendException.BadAnswer(IllegalStateException("Unconfirmed Live append"))
            }
        }
    }

    override suspend fun liveTool(name: String, arguments: String): String = withContext(Dispatchers.IO) {
        val body = LiveCodec.encodeToolCall(arguments).toRequestBody(JSON)
        // The live voice's reply waits on this, so it gives up well before the call counts the reply as lost.
        val call = http.newCall(request("live", "tools", name).post(body).build())
            .apply { timeout().timeout(LIVE_TOOL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        exchange(call, null) { it }
    }

    override suspend fun memorySummary(botId: String): String? = withContext(Dispatchers.IO) {
        try {
            exchange(request("bots", botId, "summary").get().build(), botId) { LiveCodec.decodeSummary(it) }
        } catch (e: BackendException.Http) {
            if (e.status == 404) null else throw e // this backend keeps no summary for it
        }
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

    override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> =
        eventsForCall(botId, after, beforeEvent = {}, readerClosed = {})

    // The reader can be ahead of the collector by a channel buffer. Reserve each
    // complete frame before decoding it, including unreadable evidence.
    internal fun eventsForCall(
        botId: String, after: StreamCursor?, beforeEvent: () -> Unit, readerClosed: () -> Unit,
    ): Flow<ConversationEvent> =
        stream(botId, arrayOf("bots", botId, "events"), after,
            opened = { seq, epoch, restarted, gap ->
                beforeEvent()
                ConversationEvent.StreamOpened(seq ?: 0, botId, epoch, restarted, resumable = seq != null, replayGap = gap)
            },
            decode = { frame ->
                beforeEvent()
                decode(botId, frame)
            },
            readerClosed = readerClosed)

    // Bot Chat (T-268) ---------------------------------------------------------------------------

    override suspend fun botChatHistory(botId: String, before: Long?, limit: Int): BotChatPage =
        withContext(Dispatchers.IO) {
            val url = url("bots", botId, "bot-chat", "history").newBuilder()
                .addQueryParameter("limit", limit.toString())
                .apply { if (before != null) addQueryParameter("before", before.toString()) }
                .build()
            exchange(request(url).get().build(), botId) { BotChatCodec.decodePage(it) }
        }

    override fun botChatEvents(botId: String, after: StreamCursor?): Flow<BotChatEvent> =
        stream(botId, arrayOf("bots", botId, "bot-chat", "events"), after,
            opened = { seq, epoch, restarted, _ -> BotChatEvent.Opened(seq ?: 0, epoch, restarted) },
            decode = { frame ->
                try {
                    BotChatCodec.decodeEvent(frame.data)
                } catch (e: Exception) {
                    // Never the frame or the decoder's message: either may hold what someone wrote.
                    log("skipped an unreadable frame (id ${frame.id}) on $botId's Bot Chat stream")
                    frame.id?.toLongOrNull()?.let { BotChatEvent.Other(it) }
                }
            })

    override suspend fun sendBotChat(botId: String, text: String, clientMessageId: String): SendReceipt =
        withContext(Dispatchers.IO) {
            val body = ContractCodec.encodeSend(text, clientMessageId).toRequestBody(JSON)
            exchange(request("bots", botId, "bot-chat", "messages").post(body).build(), botId) { ContractCodec.decodeReceipt(it) }
        }

    /** A server-sent event stream at [segments], resumed from [after], as [E]s: [opened] first, then each frame. */
    private fun <E> stream(
        botId: String,
        segments: Array<String>,
        after: StreamCursor?,
        opened: (Long?, String?, Boolean, Boolean) -> E,
        decode: (SseParser.Frame) -> E?,
        readerClosed: () -> Unit = {},
    ): Flow<E> = channelFlow {
        // The call in flight, so cancelling the collector can cancel it: a read blocked waiting for
        // the next line (up to a heartbeat) or a connect to an unreachable backend ends at once.
        val inFlight = AtomicReference<Call?>(null)
        val reader = launch(Dispatchers.IO) {
            try {
                follow(botId, segments, after, inFlight, opened, decode) { event -> send(event) }
            } catch (e: BackendException.Unreachable) {
                // Cancelling the call to stop the stream fails its read; that is not an error.
                ensureActive()
                throw e
            } finally {
                // EOF can also be waiting behind buffered events.
                readerClosed()
            }
        }
        reader.invokeOnCompletion { cause -> if (cause == null) close() }
        awaitClose { inFlight.get()?.cancel() }
    }

    /** Opens the stream at [segments] (again from 0 after a backend restart) and hands each event to [emit]. */
    private suspend fun <E> follow(
        botId: String,
        segments: Array<String>,
        after: StreamCursor?,
        inFlight: AtomicReference<Call?>,
        opened: (Long?, String?, Boolean, Boolean) -> E,
        decode: (SseParser.Frame) -> E?,
        emit: suspend (E) -> Unit,
    ) {
        var from = after?.seq
        var response = openStream(botId, segments, from, inFlight)
        val epoch = response.header(EPOCH_HEADER)
        // A quiet subscription already has an epoch at zero. Report its restart too,
        // but only rewind if the request skipped events. (null, 0) is an initial replay.
        val restarted = after != null && !epoch.isNullOrBlank() && epoch != after.epoch &&
            (after.seq > 0 || !after.epoch.isNullOrBlank())
        if (restarted && from != 0L) {
            response.close()
            from = 0
            response = openStream(botId, segments, 0, inFlight)
        }
        // A live-only subscription needs the backend's position at registration. Guessing
        // zero here would replay earlier messages and approvals into a new call.
        val baseline = from ?: response.header("X-Cockpit-After")?.toLongOrNull()?.takeIf { it >= 0 }
        // A retained suffix can omit a competing answer. A saved zero is a cursor too.
        // Older servers make no promise, so do not certify a hand-off across that gap.
        // A second GET after a rewind must still prove replay in the expected epoch.
        val replayEpoch = response.headers.values(EPOCH_HEADER).singleOrNull()
        val expectedEpoch = if (restarted) epoch else after?.epoch
        val gap = after != null && (replayEpoch.isNullOrBlank() || replayEpoch != expectedEpoch ||
            response.headers.values("X-Cockpit-Replay") != listOf("complete"))
        emit(opened(baseline, replayEpoch, restarted, gap))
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
                decode(frame)?.let { event -> emit(event) }
            }
        }
    }

    /**
     * Keep reading after a damaged frame, but never advance the replay cursor or admit a
     * hand-off on the frame ID alone. A later intact event can establish a new position.
     */
    private fun decode(botId: String, frame: SseParser.Frame): ConversationEvent =
        try {
            val event = ContractCodec.decodeEvent(frame.data, frame.event)
            // Do not let a draft borrow a later edit's sequence or skip it on
            // reconnect. Zero leaves the follower at its last trusted position.
            when {
                event.seq <= 0 || frame.id?.toLongOrNull() != event.seq || event.botId != botId ->
                    ConversationEvent.Unknown(0, botId, "unreadable")
                else -> event
            }
        } catch (e: IllegalArgumentException) {
            skipped(botId, frame, e)
        } catch (e: IllegalStateException) {
            skipped(botId, frame, e)
        }

    private fun skipped(botId: String, frame: SseParser.Frame, e: Exception): ConversationEvent {
        // A damaged envelope can conceal a withdrawal regardless of its event label.
        val seq = frame.id?.toLongOrNull()?.takeIf { it > 0 } ?: 0L
        log("skipped an unreadable frame (seq $seq) on $botId's stream: ${e.javaClass.simpleName}")
        return ConversationEvent.Unknown(0, botId, "unreadable")
    }

    private fun openStream(botId: String, segments: Array<String>, after: Long?, inFlight: AtomicReference<Call?>): Response {
        val url = url(*segments).newBuilder()
            .apply { if (after != null) addQueryParameter("after", after.toString()) }
            .build()
        val call = http.newCall(request(url).header("Accept", "text/event-stream").get().build())
        inFlight.set(call)
        return checked(call, botId)
    }

    private fun url(vararg segments: String): HttpUrl =
        baseUrl.toHttpUrl().newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    private fun request(vararg segments: String): Request.Builder = request(url(*segments))

    private fun request(url: HttpUrl, readKey: () -> String? = deviceKey): Request.Builder {
        val key = readKey() ?: throw BackendException.NoKey()
        return Request.Builder().url(url).header("Authorization", "Bearer $key")
    }

    /** Runs a short request and reads its whole body with [read]. */
    private fun <T> exchange(request: Request, botId: String?, read: (String) -> T): T =
        exchange(http.newCall(request), botId, read)

    private fun <T> exchange(call: Call, botId: String?, read: (String) -> T): T =
        checked(call, botId).use {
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
            code == "no_bot_chat" -> BackendException.NoBotChat(botId ?: "?")
            code == "bot_not_routed" -> BackendException.NotRouted(botId ?: "?")
            code == "no_judge" -> BackendException.NoJudge(ContractCodec.errorMessage(body) ?: "The backend has no judge.")
            code == "judge_failed" -> BackendException.JudgeFailed(ContractCodec.errorMessage(body) ?: "The backend's judge failed.")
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

        /** How long the judge may take, end to end, before the phone's rules decide (T-215). */
        const val JUDGE_TIMEOUT_MS = 3_000L

        /** How long a live read tool may take, end to end (T-226): its reply waits on it, and the call counts a reply
         *  not begun in 8 s as lost. */
        const val LIVE_TOOL_TIMEOUT_MS = 5_000L
    }
}
