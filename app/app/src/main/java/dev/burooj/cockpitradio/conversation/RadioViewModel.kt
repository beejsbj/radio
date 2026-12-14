package dev.burooj.cockpitradio.conversation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.burooj.cockpitradio.attachments.AttachmentImages
import dev.burooj.cockpitradio.attachments.AttachmentPolicy
import dev.burooj.cockpitradio.attachments.AttachmentStager
import dev.burooj.cockpitradio.attachments.SharedContent
import dev.burooj.cockpitradio.attachments.StageResult
import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.push.VisibleConversation
import dev.burooj.cockpitradio.store.BotSummary
import dev.burooj.cockpitradio.store.Conversation
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.ConversationSync
import dev.burooj.cockpitradio.store.LiveVoiceReply
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxRunner
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.store.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.io.File
import kotlinx.coroutines.launch
import java.util.UUID

sealed interface BotsState {
    data object Loading : BotsState
    /** [offline]: the backend couldn't be asked, so these are the bots the phone stored last time (T-269). */
    data class Loaded(val bots: List<Bot>, val offline: Boolean = false) : BotsState
    data class Failed(val reason: String) : BotsState
}

/**
 * What Burooj is composing for one bot beyond its words (T-223): the files he attached, which wait in
 * Radio's own storage; [prefill] is text a share put in the composer, to be taken once; [notice] says why a file
 * was refused.
 */
data class Draft(
    val attachments: List<StagedAttachment> = emptyList(),
    val prefill: String? = null,
    val notice: String? = null,
)

/**
 * What the screens talk to. Everything they show comes from [ConversationStore], the phone's own
 * copy, so a screen opens at once and never waits on the backend; [ConversationSync] and the
 * outbox keep that copy current behind it.
 */
class RadioViewModel(
    private val backend: Backend,
    private val store: ConversationStore,
    // Required: a default would make a second Outbox with its own lease, and the one-drain-at-a-time
    // guarantee would be gone. Pass RadioGraph's (T-238 F7).
    outbox: Outbox,
    private val scheduler: OutboxScheduler = OutboxScheduler.None,
    private val stager: AttachmentStager = AttachmentStager.None,
    /** Draws an image attachment (from the phone's copy while it is queued, from the backend after). */
    val images: AttachmentImages = AttachmentImages.None,
    /** Where a phone-side file is deleted. A test passes its own, so it can see the delete finish instead of waiting for a thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val sync = ConversationSync(
        backend, store,
        // positions and counts only; unit tests on a plain JVM have no android.util.Log
        log = { line -> runCatching { Log.d("CockpitRadioSync", line) } },
    )
    private val runner = OutboxRunner(outbox)

    private val _bots = MutableStateFlow<BotsState>(BotsState.Loading)
    val bots: StateFlow<BotsState> = _bots.asStateFlow()

    /** Each bot's line in the bot list: its newest message, unread count and waiting card (T-269). */
    val summaries: StateFlow<Map<String, BotSummary>> =
        store.summaries().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Whether the open conversation is following the backend, and what's wrong if it isn't. */
    val status: StateFlow<SyncStatus> = sync.status

    private val drafts = MutableStateFlow<Map<String, Draft>>(emptyMap())

    /** What a share offered and no bot has taken yet: the screen asks Burooj which bot it is for. */
    private val _pendingShare = MutableStateFlow<SharedContent?>(null)
    val pendingShare: StateFlow<SharedContent?> = _pendingShare.asStateFlow()

    private var syncJob: Job? = null
    private var syncBot: String? = null

    /**
     * The conversations whose screens are open, oldest first; sync follows the last. A screen's [open] and [close]
     * come as it enters and leaves, and a leaving screen fades for about 300 ms, so in a quick A, B, A the closes
     * arrive after the opens, or the returning A is the very screen that was leaving and never opens again. Keeping
     * the list lets any close fall back to the newest screen still open instead of stopping (T-287).
     */
    private val shown = mutableListOf<String>()

    /** The bot list's fetch and its retries; declared before init, which starts the first. */
    private var botsJob: Job? = null

    init {
        viewModelScope.launch { runner.run() }
        refreshBots()
    }

    /**
     * Shows the bots stored from last time at once, then asks the backend for the current list. The home
     * calls it when Radio comes to the front, a reconnect calls it, and so does a tap on the offline pill.
     * While the backend can't be reached the list shows as offline and is asked again by itself, each wait
     * twice the last (5 s up to 160 s, about five minutes in all), then left to those three.
     */
    fun refreshBots() {
        botsJob?.cancel()
        botsJob = viewModelScope.launch {
            // A retry keeps what is on screen; only the first load shows the stored list on its own.
            if (_bots.value !is BotsState.Loaded) {
                val stored = store.bots()
                if (stored.isNotEmpty()) _bots.value = BotsState.Loaded(stored)
            }
            var wait = BOT_RETRY_FIRST_SECONDS
            while (!fetchBots() && wait <= BOT_RETRY_LAST_SECONDS) {
                delay(wait * 1_000)
                wait *= 2
            }
        }
    }

    /** One ask for the bot list. False when the backend couldn't be reached. */
    private suspend fun fetchBots(): Boolean = try {
        // The default bot first; the rest as the backend ordered them.
        val listed = backend.listBots().sortedByDescending { it.isDefault }
        store.saveBots(listed)
        _bots.value = BotsState.Loaded(listed)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { Log.w(TAG, "Couldn't refresh the bot list", e) }
        val stored = store.bots()
        _bots.value = if (stored.isEmpty()) BotsState.Failed(e.message ?: e.toString()) else BotsState.Loaded(stored, offline = true)
        false
    }

    /** [botId]'s conversation from the phone's copy. Emits at once, then on every change. */
    fun conversation(botId: String): Flow<Conversation> = store.conversation(botId)

    /** Start following [botId] on the backend (and stop following any other). */
    fun open(botId: String) {
        shown += botId
        follow(botId)
    }

    /**
     * A screen of [botId] is gone, because it left or the app went to the background. Sync falls back to the newest
     * conversation still open, and stops when none is. So a late call for a bot that is no longer the open one changes
     * nothing, and neither does one from an earlier screen of a bot that has been opened again since (T-287).
     */
    fun close(botId: String) {
        shown.remove(botId)
        val now = shown.lastOrNull()
        if (now != null) return follow(now)
        val left = syncBot ?: return
        // What arrived while it was open has been seen (T-269).
        viewModelScope.launch { store.markRead(left) }
        syncJob?.cancel()
        syncJob = null
        syncBot = null
        // Bot B mustn't open showing A's "Thinking…" or Offline before its own stream says anything (T-269).
        sync.forget()
        if (VisibleConversation.botId == left) VisibleConversation.botId = null
    }

    private fun follow(botId: String) {
        if (syncBot == botId && syncJob?.isActive == true) return
        // Switching straight from another conversation (a notification tap while it is open): its screen is still
        // fading out, so its own close() comes late and finds this bot open and does nothing. What arrived there
        // was seen, so mark it here (T-286).
        syncBot?.takeIf { it != botId }?.let { left -> viewModelScope.launch { store.markRead(left) } }
        syncJob?.cancel()
        syncBot = botId
        // Burooj is looking at this conversation, so a reply to it needs no notification (T-221).
        VisibleConversation.botId = botId
        syncJob = viewModelScope.launch { sync.follow(botId) }
        viewModelScope.launch { store.markRead(botId) }
    }

    /**
     * Shows the message now, as pending, and delivers it as soon as the backend can be reached. It carries the
     * files attached to [botId]'s draft (T-223); a message may have no words if it has a file.
     */
    fun send(botId: String, text: String) {
        val trimmed = text.trim()
        val attached = drafts.value[botId]?.attachments.orEmpty()
        if (trimmed.isEmpty() && attached.isEmpty()) return
        val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
        // The files now belong to the outbox: they leave the draft in the same step.
        drafts.update { it + (botId to Draft(notice = null)) }
        viewModelScope.launch {
            // Stored and handed to the system together, even if the screen goes away between the
            // two: a message that is stored but never scheduled would wait for the next app open (T-238 F3).
            withContext(NonCancellable) {
                store.queueSend(botId, trimmed, clientMessageId, attached)
                // The system delivers it even if Radio is closed before the runner does.
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /**
     * Queues a voice message (T-224): [transcript] is what the phone recognised, never audio. It is stored as pending
     * with the voice-message kind, so it waits its turn behind earlier messages while the bot is busy and goes out in
     * order, and its reply comes back as a voice reply. It carries no files and leaves the draft's files alone.
     */
    fun sendVoiceMessage(botId: String, transcript: String) {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return
        val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
        viewModelScope.launch {
            withContext(NonCancellable) {
                store.queueSend(botId, trimmed, clientMessageId, emptyList(), ContractCodec.VOICE_MESSAGE)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /**
     * Asks again what a failed turn was asked (T-269): [text] goes out as a new message, a voice message if
     * [voiceMessage]. Unlike [send] it carries no files and leaves the draft alone.
     */
    fun resend(botId: String, text: String, voiceMessage: Boolean) {
        if (voiceMessage) return sendVoiceMessage(botId, text)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
        viewModelScope.launch {
            withContext(NonCancellable) {
                store.queueSend(botId, trimmed, clientMessageId, emptyList())
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /**
     * A recording that did not end in a send (the screen was left, the microphone was taken): its words go to [botId]'s
     * composer, after any words already waiting to be taken, so they are not lost and not sent unasked (T-224).
     */
    fun keepAsDraft(botId: String, text: String) {
        val words = text.trim()
        if (words.isEmpty()) return
        drafts.update { all ->
            val draft = all[botId] ?: Draft()
            all + (botId to draft.copy(prefill = listOfNotNull(draft.prefill, words).joinToString("\n")))
        }
    }

    // Voice replies (T-224) --------------------------------------------------------------------------

    /** [botId]'s voice replies as the live stream finishes them: not what catch-up or scrolling back brings in. */
    fun liveVoiceReplies(botId: String): Flow<LiveVoiceReply> = store.liveVoiceReplies.filter { it.botId == botId }

    /** Whether [messageId] was already spoken, or announced by a notification, so it must not play by itself again. */
    suspend fun isHeard(botId: String, messageId: String): Boolean = store.isHeard(botId, messageId)

    /** Remembers [messageId] as heard, across restarts. */
    fun markHeard(botId: String, messageId: String) {
        viewModelScope.launch { withContext(NonCancellable) { store.markHeard(botId, messageId) } }
    }

    // Attachments (T-223) ---------------------------------------------------------------------------

    /** What Burooj is composing for [botId]: the attached files, a share's text, and any refusal to say. */
    fun draft(botId: String): Flow<Draft> = drafts.map { it[botId] ?: Draft() }.distinctUntilChanged()

    /**
     * Copies each of [sources] (the picker's, the camera's or a share's URIs) into Radio's storage and adds it to
     * [botId]'s draft. A file Radio doesn't send, or that is too large, or that would be a sixth, is left out and
     * the draft's notice says why; the rest are still attached.
     */
    fun attach(botId: String, sources: List<String>, deleteAfter: String? = null) {
        viewModelScope.launch {
            var notice: String? = null
            for (source in sources) {
                val held = drafts.value[botId]?.attachments.orEmpty()
                if (held.size >= AttachmentPolicy.MAX_COUNT) {
                    notice = AttachmentPolicy.tooMany()
                    break
                }
                when (val staged = stager.stage(source)) {
                    is StageResult.Refused -> notice = staged.reason
                    is StageResult.Staged -> {
                        if (held.sumOf { it.size } + staged.attachment.size > AttachmentPolicy.MAX_TOTAL_BYTES) {
                            File(staged.attachment.path).delete()
                            notice = "That would make the message over 40 MB."
                        } else {
                            drafts.update { all ->
                                val draft = all[botId] ?: Draft()
                                all + (botId to draft.copy(attachments = draft.attachments + staged.attachment))
                            }
                        }
                    }
                }
            }
            drafts.update { all -> all + (botId to (all[botId] ?: Draft()).copy(notice = notice)) }
            // A camera shot's cache copy: Radio has its own now, or has refused it, and either way this one goes.
            deleteAfter?.let { withContext(NonCancellable + io) { File(it).delete() } }
        }
    }

    /** Takes [path]'s attachment out of the draft and deletes the phone's copy. */
    fun removeAttachment(botId: String, path: String) {
        drafts.update { all ->
            val draft = all[botId] ?: return@update all
            all + (botId to draft.copy(attachments = draft.attachments.filterNot { it.path == path }, notice = null))
        }
        // On [io] from the start, with no hop back to the main thread afterwards: a delete the view model's
        // end cancels before it begins leaves a file the next start's sweep removes.
        viewModelScope.launch(io) { File(path).delete() }
    }

    /** The composer has taken the share's text (or the refusal's notice has been read). */
    fun consumeDraftText(botId: String) {
        drafts.update { all -> all[botId]?.let { all + (botId to it.copy(prefill = null)) } ?: all }
    }

    fun dismissNotice(botId: String) {
        drafts.update { all -> all[botId]?.let { all + (botId to it.copy(notice = null)) } ?: all }
    }

    /** Android's share menu handed Radio [content]; the screen asks which bot it is for. */
    fun offerShare(content: SharedContent) {
        _pendingShare.value = content
    }

    /** Burooj left the share without choosing a bot. */
    fun cancelShare() {
        _pendingShare.value = null
    }

    /**
     * Puts the pending share in [botId]'s composer: its text as the draft's words and its files as attachments, for
     * Burooj to add a word to and send. Nothing reaches the bot until he sends it (provisional: see the T-223 notes).
     */
    fun shareTo(botId: String) {
        val content = _pendingShare.value ?: return
        _pendingShare.value = null
        drafts.update { all -> all + (botId to (all[botId] ?: Draft()).copy(prefill = content.text.ifEmpty { null })) }
        if (content.uris.isNotEmpty()) attach(botId, content.uris)
    }

    /** Burooj tapped [choice] on an approval or question card: shown at once, delivered through the outbox. */
    fun answer(botId: String, cardId: String, choice: String) {
        viewModelScope.launch {
            // Like a message: stored and handed to the system together, so the system delivers the
            // tap even if Radio is closed first (T-228, T-238 F3).
            withContext(NonCancellable) {
                store.answer(botId, cardId, choice)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /** Burooj sent several [choices] on a multi-select question card, like [answer]. */
    fun answerChoices(botId: String, cardId: String, choices: List<String>) {
        viewModelScope.launch {
            // Like a message: stored and handed to the system together, so the system delivers the
            // tap even if Radio is closed first (T-228, T-238 F3).
            withContext(NonCancellable) {
                store.answerChoices(botId, cardId, choices)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    /** Lets a message marked not sent go, with its files (T-251). */
    fun discard(botId: String, messageId: String) {
        viewModelScope.launch { withContext(NonCancellable) { store.discardFailed(botId, messageId) } }
    }

    /** Tries a message marked not sent again. */
    fun retry(botId: String, messageId: String) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                store.retry(botId, messageId)
                scheduler.schedule()
            }
            runner.kick()
        }
    }

    private val _loadingOlder = MutableStateFlow(false)

    /** Whether an older page is being fetched right now. */
    val loadingOlder: StateFlow<Boolean> = _loadingOlder.asStateFlow()

    /**
     * Fetches the next older page of [botId]'s conversation (the screen asks when Burooj scrolls back to
     * the top). Asking again while one is on its way does nothing, so a restless scroll never fetches
     * several pages at once.
     */
    fun loadOlder(botId: String) {
        if (!_loadingOlder.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                sync.loadOlder(botId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: the older page is still there to fetch later.
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    /** Signal came back: try what's queued now instead of at the next retry. */
    fun networkAvailable() {
        runner.kick()
        // The bot list too (T-269). The network callback runs on its own thread; the refresh is the main thread's.
        viewModelScope.launch { refreshBotsIfOffline() }
    }

    /** Asks for the bot list again if it is showing as offline or couldn't be loaded; Radio coming to the front calls it. */
    fun refreshBotsIfOffline() {
        val stale = when (val bots = _bots.value) {
            BotsState.Loading -> false
            is BotsState.Loaded -> bots.offline
            is BotsState.Failed -> true
        }
        if (stale) refreshBots()
    }

    override fun onCleared() {
        syncJob?.cancel()
        if (VisibleConversation.botId == syncBot) VisibleConversation.botId = null
    }

    companion object {
        private const val TAG = "RadioViewModel"

        /** The bot list's first automatic retry while offline; each later one waits twice as long. */
        const val BOT_RETRY_FIRST_SECONDS = 5L

        /** The longest automatic wait; after it, only a reconnect, the pill or coming back to Radio asks again. */
        const val BOT_RETRY_LAST_SECONDS = 160L
    }
}
