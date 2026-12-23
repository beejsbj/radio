package dev.burooj.cockpitradio.contract.fakes

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Runs each ID once, whoever collects it, and replays its events to everyone who does. */
internal class Runs<R, E>(
    private val scope: CoroutineScope,
    private val isLast: (E) -> Boolean,
) {
    private class Run<R, E>(
        val request: R,
    ) {
        val log = MutableStateFlow<List<E>>(emptyList())

        @Volatile
        var job: Job? = null
    }

    private val runs = HashMap<String, Run<R, E>>()

    /** [reused] is the only event when [id] was used with another [request]. [work] returns the last event. */
    fun start(
        id: String,
        request: R,
        reused: E,
        work: suspend (emit: (E) -> Unit) -> E,
    ): Flow<E> =
        flow {
            var isNew = false
            val run =
                synchronized(runs) {
                    runs.getOrPut(id) {
                        isNew = true
                        Run(request)
                    }
                }
            if (run.request != request) {
                emit(reused)
                return@flow
            }
            if (isNew) run.job = scope.launch { add(run, work { add(run, it) }) }
            var next = 0
            emitAll(
                run.log.transformWhile { log ->
                    while (next < log.size) emit(log[next++])
                    log.isEmpty() || !isLast(log.last())
                },
            )
        }

    fun cancel(
        id: String,
        last: E,
    ) {
        val run = synchronized(runs) { runs[id] } ?: return
        add(run, last)
        run.job?.cancel()
    }

    private fun add(
        run: Run<R, E>,
        event: E,
    ) = run.log.update { log -> if (log.isNotEmpty() && isLast(log.last())) log else log + event }
}
