package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.voice.Sound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turns a spoken conversation's changes into sounds. A typed one stays silent.
 *
 * A wait of over [WAIT_MS] is never silent: a soft tick says it's still working.
 */
class ConversationSounds(
    scope: CoroutineScope,
    private val states: Flow<RadioUiState>,
    private val play: (Sound) -> Unit,
) {
    private var before = RadioPhase.IDLE

    /** Between Radio starting to listen and stopping again. */
    private var spoken = false

    /** Set before a conversation he started by saying Radio's name. */
    @Volatile
    var calledByName = false

    init {
        scope.launch {
            states.distinctUntilChangedBy { it.phase }.collectLatest { state ->
                val from = before
                before = state.phase
                changed(from, state)
                if (state.phase == RadioPhase.THINKING && spoken) {
                    while (true) {
                        delay(WAIT_MS)
                        play(Sound.STILL_WORKING)
                    }
                }
            }
        }
    }

    private suspend fun changed(
        from: RadioPhase,
        state: RadioUiState,
    ) {
        when (state.phase) {
            RadioPhase.LISTENING -> {
                if (!spoken) {
                    spoken = true
                    // Often he says the name and goes straight on, and the sound would drown his first words.
                    val waits = !calledByName || withTimeoutOrNull(PAUSE_MS) { states.first { it.heIsSpeaking } } == null
                    calledByName = false
                    if (waits) play(Sound.LISTENING)
                } else if (from == RadioPhase.THINKING && state.finishedSilently()) {
                    play(Sound.DONE)
                }
            }

            RadioPhase.THINKING -> {
                if (spoken) play(Sound.WORKING)
            }

            RadioPhase.ERROR -> {
                if (spoken) play(Sound.FAILED)
            }

            RadioPhase.IDLE -> {
                if (spoken) play(Sound.STOPPED_LISTENING)
                spoken = false
            }

            RadioPhase.SPEAKING, RadioPhase.MUTED -> {
                Unit
            }
        }
    }

    /** Told apart from him cutting it short: the last thing in the conversation is a result. */
    private fun RadioUiState.finishedSilently(): Boolean {
        val last = entries.lastOrNull() ?: return false
        return last.role == EntryRole.RADIO || (last.role == EntryRole.TOOL && last.status == "Done")
    }

    private companion object {
        const val WAIT_MS = 2_000L

        /** After the name. If he goes straight on, speech is found within a tenth of a second. */
        const val PAUSE_MS = 500L
    }
}
