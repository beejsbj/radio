package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.call.CallAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** A send can outlive End. Check the call's original pairing on both sides of every key read. */
internal fun pairedTranscriptKey(pairing: String?, current: () -> String?, key: () -> String?): () -> String? = {
    if (pairing == null || current() != pairing) null else key()?.takeIf { current() == pairing }
}

/** Radio's own appends only. Nothing is written to an outbox or reconstructed from the screen. */
internal class LiveExchangeSender(
    private val sends: CoroutineScope,
    private val backend: Backend,
    private val unconfirmed: (Int) -> Unit,
) {
    private val order = Mutex()

    fun enqueue(action: CallAction.KeepLiveExchange) {
        val lines = CallRuntime.liveLines(action.lines)
        if (lines.isEmpty()) return
        val id = action.exchangeId
        val eligible = action.retryEligible && lines.size == action.lines.size
        // Join the FIFO before leaving the call's serial queue.
        sends.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Include time behind other appends so a long outage can't keep words indefinitely.
                withTimeoutOrNull(30_000) {
                    order.withLock {
                        // Leave the serial queue before even the first (uncontended) HTTP call.
                        yield()
                        try {
                            backend.keepLiveExchange(id, lines)
                        } catch (e: BackendException) {
                            val transient = e is BackendException.Unreachable || e is BackendException.Http && e.retryable
                            if (!eligible || !transient) throw e
                            delay(500)
                            backend.keepLiveExchange(id, lines)
                        }
                    }
                } ?: unconfirmed(lines.size)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                unconfirmed(lines.size)
            }
        }
    }
}
