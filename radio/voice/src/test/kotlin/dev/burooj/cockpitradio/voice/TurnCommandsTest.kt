package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.voice.TurnCommands.Found
import dev.burooj.cockpitradio.voice.TurnCommands.Kind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TurnCommandsTest {
    @Test
    fun `said by itself after a pause, a command is taken out of his words`() {
        assertEquals(Found(Kind.SEND_NOW, "text Sam I'm late"), TurnCommands.find("text Sam I'm late", "Send now."))
        assertEquals(Found(Kind.HOLD_ON, "book a table"), TurnCommands.find("book a table", "hold on"))
        assertEquals(Found(Kind.HOLD_ON, "book a table,"), TurnCommands.find("book a table,", "hold on"))
        assertEquals(Found(Kind.HOLD_ON, ""), TurnCommands.find("", "Hold on a second"))
    }

    @Test
    fun `inside a sentence it is just words`() {
        assertNull(TurnCommands.find("", "what should I send now"))
        assertNull(TurnCommands.find("text Sam", "send now or it will be late"))
        assertNull(TurnCommands.find("", "hold on to the tickets"))
        assertNull(TurnCommands.find("tell her to", "hold on"), "a pause in the middle of the sentence")
        assertNull(TurnCommands.find("tell her to,", "hold on"))
        assertNull(TurnCommands.find("which letter should I", "send now"))
        assertNull(TurnCommands.find("", "send now"), "nothing to send")
    }
}
