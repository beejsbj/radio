package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.HistoryPage
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the call service asks the backend for before a call: the bot's voice for the engine it
 * speaks with. Whatever the backend says or fails to say, a call gets a voice (T-212 review).
 */
class CallVoiceTest {
    private fun listing(vararg botJson: String) = FakeBackend("""{"contract":"v0","bots":[${botJson.joinToString(",")}]}""", "")

    private fun bot(extra: String = "") = """{"id":"otto","name":"Otto"$extra}"""

    @Test fun `a bot the backend names a voice for is spoken in it, in each engine`() = runTest {
        val backend = FakeBackend.fromFixtures()

        assertEquals("am_michael", lookupVoice(backend, "otto", VoiceEngine.Kokoro))
        assertEquals("M1", lookupVoice(backend, "otto", VoiceEngine.Supertonic))
    }

    @Test fun `a bot the backend doesn't list gets the engine's default voice`() = runTest {
        assertEquals("", lookupVoice(FakeBackend.fromFixtures(), "nobody", VoiceEngine.Kokoro))
    }

    @Test fun `an older bot list with no voice field gets the engine's default voice`() = runTest {
        assertEquals("", lookupVoice(listing(bot()), "otto", VoiceEngine.Kokoro))
        assertEquals("", lookupVoice(listing(bot()), "otto", VoiceEngine.Supertonic))
    }

    @Test fun `a voice that is null or the wrong shape gets the engine's default voice`() = runTest {
        for (voice in listOf("null", """"af_bella"""", "[]", """{"kokoro":null}""", """{"kokoro":{"id":"af_bella"}}""")) {
            assertEquals(voice, "", lookupVoice(listing(bot(""","voice":$voice""")), "otto", VoiceEngine.Kokoro))
        }
    }

    @Test fun `a voice named only for an engine Radio doesn't have gets the engine's default voice`() = runTest {
        val backend = listing(bot(""","voice":{"festival":"slt"}"""))

        assertEquals("", lookupVoice(backend, "otto", VoiceEngine.Kokoro))
        assertEquals("", lookupVoice(backend, "otto", VoiceEngine.Supertonic))
    }

    @Test fun `a voice named for one engine is not borrowed by the other`() = runTest {
        val backend = listing(bot(""","voice":{"kokoro":"bm_george"}"""))

        assertEquals("bm_george", lookupVoice(backend, "otto", VoiceEngine.Kokoro))
        assertEquals("", lookupVoice(backend, "otto", VoiceEngine.Supertonic))
    }

    @Test fun `a backend that can't be read gets the engine's default voice`() = runTest {
        val broken = object : StubBackend() {
            override suspend fun listBots(): List<Bot> = error("backend unreachable")
        }

        assertEquals("", lookupVoice(broken, "otto", VoiceEngine.Kokoro))
    }

    @Test fun `a backend that never answers doesn't hold the call back`() = runTest {
        val slow = object : StubBackend() {
            override suspend fun listBots(): List<Bot> {
                delay(60_000)
                return FakeBackend.fromFixtures().listBots()
            }
        }

        assertEquals("", lookupVoice(slow, "otto", VoiceEngine.Kokoro))
        assertEquals("the lookup gave up after its timeout, not the backend's own", VOICE_LOOKUP_TIMEOUT_MS, currentTime)
    }

    private abstract class StubBackend : Backend {
        override suspend fun sendText(botId: String, text: String, clientMessageId: String): SendReceipt = error("unused")
        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?): SendReceipt = error("unused")
        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> = error("unused")
        override suspend fun history(botId: String, before: Long?, limit: Int): HistoryPage = error("unused")
        override suspend fun answerApproval(botId: String, approvalId: String, choice: String): Unit = error("unused")
        override suspend fun answerQuestion(botId: String, questionId: String, answer: String): Unit = error("unused")
        override suspend fun answerQuestionChoices(botId: String, questionId: String, answers: List<String>): Unit = error("unused")
    }
}
