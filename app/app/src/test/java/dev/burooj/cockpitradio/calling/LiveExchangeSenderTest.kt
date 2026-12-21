package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.backend.LiveLine
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LiveExchangeSenderTest {
    private val original = listOf(TranscriptLine(1, Speaker.Burooj, "hello"), TranscriptLine(2, Speaker.Radio, "hi"))
    private val action = CallAction.KeepLiveExchange("one", original, retryEligible = true)
    private val failures = mutableListOf<Int>()

    private fun sender(scope: CoroutineScope, append: suspend (String, List<LiveLine>) -> Unit): LiveExchangeSender {
        val backend = object : Backend by FakeBackend(Fixtures.read("bots.json"), null) {
            override suspend fun keepLiveExchange(exchangeId: String, lines: List<LiveLine>) = append(exchangeId, lines)
        }
        return LiveExchangeSender(scope, backend) { failures.add(it) }
    }

    @Test fun lostAnswerRetriesTheFrozenExchangeBeforeTheNextAppend() = runTest {
        val seen = mutableListOf<Pair<String, List<LiveLine>>>()
        val sender = sender(this) { id, lines ->
            seen += id to lines
            if (seen.size == 1) throw BackendException.Unreachable(IOException("lost reply"))
        }
        val input = original.toMutableList()
        sender.enqueue(action.copy(lines = input))
        input.clear()
        sender.enqueue(action.copy(exchangeId = "two"))
        advanceUntilIdle()
        assertEquals(listOf("one", "one", "two").map { it to CallRuntime.liveLines(original) }, seen)
        assertEquals(emptyList<Int>(), failures)
    }

    @Test fun onlyTheEngineCanPermitOneExtraTransientAttempt() = runTest {
        val attempts = mutableListOf<String>()
        val sender = sender(this) { id, _ ->
            attempts += id
            throw when (id) {
                "bad" -> BackendException.BadAnswer(IllegalStateException("partial"))
                "auth" -> BackendException.Unauthorized()
                "conflict" -> BackendException.Http(409, "conflict")
                "cancel" -> CancellationException()
                else -> BackendException.Http(503, "temporary")
            }
        }
        sender.enqueue(action)
        sender.enqueue(CallAction.KeepLiveExchange("untagged", original.map { it.copy(turnId = "untagged") }))
        for (id in listOf("bad", "auth", "conflict", "cancel")) sender.enqueue(action.copy(exchangeId = id))
        advanceUntilIdle()
        assertEquals(listOf("one", "one", "untagged", "bad", "auth", "conflict", "cancel"), attempts)
        assertEquals(List(5) { 2 }, failures)
    }

    @Test fun cancellingDuringTheWaitPreventsTheRetry() = runTest {
        var attempts = 0
        val owner = CoroutineScope(coroutineContext + Job())
        sender(owner) { _, _ ->
            attempts++
            throw BackendException.Http(408, "timeout")
        }.enqueue(action)
        assertEquals("must not block the call's serial queue", 0, attempts)
        runCurrent()
        owner.cancel()
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertEquals(emptyList<Int>(), failures)
    }

    @Test fun aNewPairingCannotReceiveAnOldExchange() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(503).body("{}").build())
            server.enqueue(MockResponse.Builder().code(409).body("{}").build())
            var pairing = "initial"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request()).also { pairing = "replacement" }
            }.build()
            val backend = HermesBackend(server.url("/cockpit/v0").toString(), deviceKey = { "other" }, client = client,
                transcriptKey = pairedTranscriptKey("initial", { pairing }, { "first" }))
            coroutineScope { LiveExchangeSender(this, backend) { failures.add(it) }.enqueue(action) }
            assertEquals(1, server.requestCount)
            assertEquals("Bearer first", server.takeRequest().headers["Authorization"])
            assertEquals(listOf(2), failures)
            pairing = "initial"
            val raced = pairedTranscriptKey("initial", { pairing }) {
                pairing = "changed"
                "other"
            }
            assertEquals(null, raced())
            assertEquals(null, pairedTranscriptKey(null, { null }, { "other" })())
        }
    }
}
