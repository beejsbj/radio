package dev.burooj.cockpitradio.conversation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

sealed interface BotsState {
    data object Loading : BotsState
    data class Loaded(val bots: List<Bot>) : BotsState
    data class Failed(val reason: String) : BotsState
}

/** Whether a bot's stream is connected, and if not, or if a send to it failed, why. */
data class StreamState(val connected: Boolean = false, val problem: String? = null)

class RadioViewModel(private val backend: Backend) : ViewModel() {
    private val _bots = MutableStateFlow<BotsState>(BotsState.Loading)
    val bots: StateFlow<BotsState> = _bots.asStateFlow()

    private val _transcripts = MutableStateFlow<Map<String, Transcript>>(emptyMap())
    val transcripts: StateFlow<Map<String, Transcript>> = _transcripts.asStateFlow()

    /** Each bot's stream state, so one bot's trouble never shows on another bot's screen. */
    private val _streams = MutableStateFlow<Map<String, StreamState>>(emptyMap())
    val streams: StateFlow<Map<String, StreamState>> = _streams.asStateFlow()

    // One stream is followed at a time: the open conversation's.
    private var streamJob: Job? = null
    private var streamBot: String? = null

    init {
        refreshBots()
    }

    fun refreshBots() {
        _bots.value = BotsState.Loading
        viewModelScope.launch {
            _bots.value = try {
                // The default bot first; the rest as the backend ordered them.
                BotsState.Loaded(backend.listBots().sortedByDescending { it.isDefault })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BotsState.Failed(e.message ?: e.toString())
            }
        }
    }

    /** Start following [botId]'s stream (and stop following any other). */
    fun open(botId: String) {
        if (streamBot == botId && streamJob?.isActive == true) return
        streamJob?.cancel()
        streamBot = botId
        setStream(botId) { StreamState() }
        streamJob = viewModelScope.launch {
            var backoffMs = 1_000L
            while (isActive) {
                // First connection: replay what the backend still holds, then follow.
                val after = transcript(botId).cursor ?: StreamCursor(null, 0L)
                try {
                    backend.events(botId, after).collect { event ->
                        if (event is ConversationEvent.StreamOpened) {
                            setStream(botId) { StreamState(connected = true) }
                            backoffMs = 1_000L
                        }
                        update(botId) { it.apply(event) }
                    }
                    setStream(botId) { StreamState(connected = false, problem = "Reconnecting…") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BackendException.Unauthorized) {
                    setStream(botId) { StreamState(problem = e.message) }
                    return@launch
                } catch (e: Exception) {
                    setStream(botId) { StreamState(problem = e.message ?: "Disconnected") }
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
            }
        }
    }

    /**
     * Stop following [botId]'s stream; the screen calls this when it leaves or goes to the
     * background. A late call for a bot that is no longer the open one changes nothing.
     */
    fun close(botId: String) {
        if (streamBot != botId) return
        streamJob?.cancel()
        streamJob = null
        streamBot = null
        setStream(botId) { it.copy(connected = false) }
    }

    fun send(botId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
        update(botId) { it.sending(clientMessageId, trimmed) }
        viewModelScope.launch {
            try {
                backend.sendText(botId, trimmed, clientMessageId)
                update(botId) { it.sent(clientMessageId) }
                setStream(botId) { if (it.connected) it.copy(problem = null) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update(botId) { it.failed(clientMessageId) }
                setStream(botId) { it.copy(problem = e.message) }
            }
        }
    }

    fun transcript(botId: String): Transcript = _transcripts.value[botId] ?: Transcript()

    fun stream(botId: String): StreamState = _streams.value[botId] ?: StreamState()

    private fun update(botId: String, change: (Transcript) -> Transcript) {
        _transcripts.update { all -> all + (botId to change(all[botId] ?: Transcript())) }
    }

    private fun setStream(botId: String, change: (StreamState) -> StreamState) {
        _streams.update { all -> all + (botId to change(all[botId] ?: StreamState())) }
    }

    override fun onCleared() {
        streamJob?.cancel()
    }
}
