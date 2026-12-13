package dev.burooj.cockpitradio.conversation

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** The screen-facing state: per-bot streams, and opening and closing them. */
@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelTest {
    /** Each bot's stream opens at once and then stays quiet until it is cancelled. */
    private class QuietBackend : Backend {
        val open = mutableSetOf<String>()

        override suspend fun listBots() = listOf(Bot("otto", "Otto", null, null, null, true), Bot("rose", "Rose", null, null, null, false))

        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt =
            if (botId == "rose") throw BackendException.Unreachable(IOException("no route to host"))
            else SendReceipt(botId, clientMessageId, clientMessageId)
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt =
            SendReceipt(botId, clientMessageId, clientMessageId)

        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = flow {
            open += botId
            try {
                emit(ConversationEvent.StreamOpened(after?.seq ?: 0, botId, "e1", restarted = false))
                awaitCancellation()
            } finally {
                open -= botId
            }
        }
    }

    private val backend = QuietBackend()

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `a failed send shows on its own bot, not on the open one`() {
        val model = RadioViewModel(backend)
        model.open("otto")

        model.send("rose", "hello")

        val otto = model.streams.value["otto"]
        assertNotNull(otto)
        assertTrue(otto!!.connected)
        assertNull(otto.problem)
        assertTrue(model.streams.value["rose"]?.problem.orEmpty().contains("no route to host"))
    }

    @Test fun `closing the open bot stops its stream, and closing another bot does not`() {
        val model = RadioViewModel(backend)
        model.open("otto")

        model.close("rose") // a screen for another bot going away late
        assertEquals(setOf("otto"), backend.open)

        model.close("otto")
        assertEquals(emptySet<String>(), backend.open)
        assertFalse(model.streams.value["otto"]?.connected ?: false)
    }
}
