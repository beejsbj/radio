package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.flow.Flow

/**
 * The system that hosts the bots and their conversations (glossary: Backend).
 *
 * Implementations: [HermesBackend] (Hermes Agent through the cockpit plugin, contract v0),
 * [FakeBackend] (fixtures recorded from the plugin's tests), and later Threebot.
 *
 * Contract v0 covers what this interface declares today: the bot list, sending text, and one bot's
 * live event stream. The spec's later needs arrive as further contract versions and land here as
 * new members, in roughly this order:
 *  - history pages per bot (the conversation store syncs from them);
 *  - voice messages (transcript only);
 *  - attachment upload;
 *  - answering approvals and questions;
 *  - memory summaries; appending a call transcript without running a turn;
 *  - push registration (ntfy / UnifiedPush);
 *  - the live-voice credential, read tools, the judge, and feedback intake.
 */
interface Backend {
    /** Every bot the backend serves, in display order. */
    suspend fun listBots(): List<Bot>

    /**
     * Hand [text] to [botId]'s conversation. Everything the bot does next arrives on [events].
     * [clientMessageId] is chosen by the app so the echo on the stream can be matched to the
     * message it already shows.
     */
    suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt

    /**
     * Hand one of Burooj's call turns to [botId] as a voice turn: the [transcript] recognised on
     * the phone, never audio. The bot treats it as spoken (on Hermes Agent, a voice message), so
     * its reply is phrased to be heard. Replies arrive on [events] like any other.
     */
    suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt

    /**
     * [botId]'s live events. With [after] the stream first replays what the backend still holds
     * after that cursor; null means live events only. The first item is always
     * [ConversationEvent.StreamOpened], sent as soon as the backend accepts the stream. When the
     * backend has restarted since [after]'s epoch, the stream replays from the start of the new
     * epoch and says so. The flow ends when the connection does, and cancelling its collector
     * closes the connection at once; callers reconnect from the cursor they hold.
     */
    fun events(botId: String, after: StreamCursor? = null): Flow<ConversationEvent>
}

/**
 * Where one bot's stream resumes: the backend's [epoch] (a new one each time it starts) and the last
 * [seq] seen in it. Sequence numbers count within an epoch, so the two travel together, per bot.
 */
data class StreamCursor(val epoch: String?, val seq: Long)

data class Bot(
    val id: String,
    val name: String,
    val description: String?,
    val color: String?,
    val faceUrl: String?,
    val isDefault: Boolean,
)

data class SendReceipt(val botId: String, val clientMessageId: String, val messageId: String)

/** What can go wrong talking to a backend, in terms the screens can explain. */
sealed class BackendException(message: String) : Exception(message) {
    class Unauthorized : BackendException("The backend refused Radio's key.")
    class NoKey : BackendException("Radio has no device key yet.")
    class UnknownBot(botId: String) : BackendException("No bot \"$botId\" on the backend.")
    class NotRouted(botId: String) : BackendException("\"$botId\" isn't routed for Radio yet.")
    class Http(val status: Int, message: String) : BackendException(message)
    class Unreachable(cause: Throwable) : BackendException("Can't reach the backend: ${cause.message}")
}
