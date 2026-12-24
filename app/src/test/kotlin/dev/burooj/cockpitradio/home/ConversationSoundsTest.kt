package dev.burooj.cockpitradio.home

import dev.burooj.cockpitradio.voice.Sound
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationSoundsTest {
    private val state = MutableStateFlow(RadioUiState())
    private val played = mutableListOf<Sound>()

    private fun TestScope.phase(
        phase: RadioPhase,
        vararg entries: ConversationEntry,
    ) {
        state.value = state.value.copy(phase = phase, entries = state.value.entries + entries)
        runCurrent()
    }

    private fun TestScope.start(): ConversationSounds = ConversationSounds(backgroundScope, state) { played += it }.also { runCurrent() }

    @Test
    fun `a long wait is never silent`() =
        runTest {
            start()
            phase(RadioPhase.LISTENING)
            phase(RadioPhase.THINKING)
            advanceTimeBy(6_100)
            assertEquals(listOf(Sound.LISTENING, Sound.WORKING, Sound.STILL_WORKING, Sound.STILL_WORKING, Sound.STILL_WORKING), played)
            phase(RadioPhase.SPEAKING)
            advanceTimeBy(10_000)
            assertEquals(5, played.size)
        }

    @Test
    fun `an answer without words, a failure and the end each sound different`() =
        runTest {
            start()
            phase(RadioPhase.LISTENING)
            phase(RadioPhase.THINKING)
            phase(RadioPhase.LISTENING, ConversationEntry(id = "1", role = EntryRole.TOOL, text = "Timer", status = "Done"))
            phase(RadioPhase.THINKING)
            phase(RadioPhase.ERROR)
            phase(RadioPhase.IDLE)
            assertEquals(
                listOf(Sound.LISTENING, Sound.WORKING, Sound.DONE, Sound.WORKING, Sound.FAILED, Sound.STOPPED_LISTENING),
                played,
            )
        }

    @Test
    fun `typing makes no sound`() =
        runTest {
            start()
            phase(RadioPhase.THINKING)
            advanceTimeBy(10_000)
            phase(RadioPhase.IDLE)
            assertEquals(emptyList<Sound>(), played)
        }

    @Test
    fun `called by name, it says it's listening only once he stops for it, never over his words`() =
        runTest {
            val sounds = start()
            sounds.calledByName = true
            phase(RadioPhase.LISTENING)
            assertEquals(emptyList<Sound>(), played)
            advanceTimeBy(600)
            assertEquals(listOf(Sound.LISTENING), played)
            phase(RadioPhase.IDLE)
            played.clear()

            sounds.calledByName = true
            phase(RadioPhase.LISTENING)
            advanceTimeBy(100)
            state.value = state.value.copy(heIsSpeaking = true)
            advanceTimeBy(5_000)
            state.value = state.value.copy(heIsSpeaking = false)
            phase(RadioPhase.THINKING)
            assertEquals(listOf(Sound.WORKING), played)
            phase(RadioPhase.IDLE)
            played.clear()

            // Tapped, he is waiting for it.
            phase(RadioPhase.LISTENING)
            assertEquals(listOf(Sound.LISTENING), played)
        }
}
