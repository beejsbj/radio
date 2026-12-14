package dev.burooj.cockpitradio.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-224: how the app writes a voice message and reads the kind of what comes back. */
class ContractCodecVoiceMessageTest {
    @Test fun `a voice message is sent as its transcript with its kind, and nothing else`() {
        val body = ContractCodec.encodeSend("remind me at five", "c_1", ContractCodec.VOICE_MESSAGE)
        assertTrue(body.contains(""""kind":"voice_message""""))
        assertTrue(body.contains(""""text":"remind me at five""""))
        assertFalse("no audio field of any kind", body.contains("audio"))
    }

    @Test fun `a typed message still carries no kind`() {
        assertFalse(ContractCodec.encodeSend("hi", "c_1").contains("kind"))
    }

    @Test fun `a bot's reply keeps the kind the plugin gave it, as it grows and when it is done, and has none from an older plugin`() {
        fun frame(type: String, kind: String?) =
            """{"seq":5,"bot":"otto","type":"$type","at":"t","data":{"message_id":"m","turn_id":"t1","text":"x"${kind?.let { ""","kind":"$it"""" }.orEmpty()}}}"""
        val delta = ContractCodec.decodeEvent(frame("message.delta", "voice_reply")) as ConversationEvent.BotText
        val done = ContractCodec.decodeEvent(frame("message.completed", "voice_reply")) as ConversationEvent.BotText
        val old = ContractCodec.decodeEvent(frame("message.completed", null)) as ConversationEvent.BotText
        assertEquals(ContractCodec.VOICE_REPLY, delta.kind)
        assertEquals(ContractCodec.VOICE_REPLY, done.kind)
        assertEquals(ContractCodec.TEXT, old.kind)
    }

    @Test fun `history keeps the kind of a bot's reply too`() {
        val page = ContractCodec.decodeHistory(
            """{"contract":"v0","bot":"otto","messages":[{"position":1,"message_id":"m","role":"assistant","text":"x","complete":true,"created_at":"t","kind":"voice_reply"}],"next_before":null}""",
        )
        assertEquals(ContractCodec.VOICE_REPLY, page.messages.single().kind)
    }
}
