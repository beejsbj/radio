package dev.burooj.cockpitradio.contract

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Does a piece of work handed over in words. This is how a voice with no tools of its own reaches the phone: Live hands
 * the request to the worker that Command registers. Registers like an [Engine].
 */
interface Worker {
    val id: String
    val availability: StateFlow<Availability>

    /**
     * Starts [request] when collected, and reports it: any number of [JobEvent.Progress], then exactly one
     * [JobEvent.Finished], then the flow ends. It never throws a failure. As with [PhoneTools.call], one
     * [WorkRequest.jobId] runs once however often it's collected, and only [cancel] stops it.
     */
    fun run(request: WorkRequest): Flow<JobEvent>

    /** Stops the job and its tool calls. It then finishes as [JobResult.Cancelled]. Once finished, no effect. */
    fun cancel(jobId: String)
}

/**
 * @property jobId chosen by whoever hands it over. Not tied to a turn or a reply, so cutting off speech leaves it alone.
 * @property request what he wants, in words.
 * @property context the talk around it, oldest first, so "that one" can be understood.
 */
data class WorkRequest(
    val jobId: String,
    val request: String,
    val context: List<Said> = emptyList(),
)

sealed interface JobEvent {
    /** What it's doing now, such as "Opening the clock". Replaces the one before. Never means anything is done. */
    data class Progress(
        val text: String,
    ) : JobEvent

    data class Finished(
        val result: JobResult,
    ) : JobEvent
}

/** How a job ended. Only [Done] means the work happened. */
sealed interface JobResult {
    /** @property text what to tell him. */
    data class Done(
        val text: String,
    ) : JobResult

    /** Includes getting stuck, with where in the message. */
    data class Failed(
        val failure: Failure,
    ) : JobResult

    /** Stopped on purpose. Steps already taken stay taken. */
    data object Cancelled : JobResult
}
