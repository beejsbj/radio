package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.JudgeAnswer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T-311, #44 round 2 (Sonnet F1): the one hop from the engine's decision to the wire. The engine's tests stop at
 * [CallAction.SendVoiceTurn] and the backend's start at its call, so this runs a real [CallRuntime] with a backend that
 * records what length each turn carried.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallRuntimeReplyLengthTest {
    private val otto = CallBot("otto", "Otto")

    @Test
    fun `each turn's length reaches the backend as the wire's reply_length`() = runBlocking {
        val sent = Channel<Pair<String, String?>>(Channel.UNLIMITED)
        val backend = object : Backend by FakeBackend("""{"contract":"v0","bots":[]}""", "") {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String, replyLength: String?): SendReceipt {
                sent.send(clientMessageId to replyLength)
                return SendReceipt(botId, clientMessageId, clientMessageId)
            }
        }
        val runtime = CallRuntime(RuntimeEnvironment.getApplication(), backend, otto, onEnded = {}, lockedNow = { false })

        val turns = listOf(
            "t1" to JudgeAnswer.ReplyLength.Long,
            "t2" to JudgeAnswer.ReplyLength.Short,
            "t3" to JudgeAnswer.ReplyLength.Usual,
        )
        for ((id, length) in turns) {
            runtime.perform(CallAction.SendVoiceTurn(otto, "walk me through how the backup works", id, length))
            assertEquals(id to replyLengthWire(length), withTimeout(10_000) { sent.receive() })
        }
    }

    private fun replyLengthWire(length: JudgeAnswer.ReplyLength): String? = when (length) {
        JudgeAnswer.ReplyLength.Long -> "long"
        JudgeAnswer.ReplyLength.Short -> "short"
        JudgeAnswer.ReplyLength.Usual -> null
    }
}
