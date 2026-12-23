package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.Availability
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.WorkRequest
import dev.burooj.cockpitradio.contract.Worker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** A [Worker] that does [work]. Pass `progress` what it's doing now. */
class FakeWorker(
    override val id: String = "fake-worker",
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val work: suspend (request: WorkRequest, progress: (String) -> Unit) -> JobResult = { request, _ ->
        JobResult.Done("Did: ${request.request}")
    },
) : Worker {
    private val runs = Runs<WorkRequest, JobEvent>(scope) { it is JobEvent.Finished }

    override val availability = MutableStateFlow<Availability>(Availability.Ready())

    override fun run(request: WorkRequest): Flow<JobEvent> =
        runs.start(
            request.jobId,
            request,
            JobEvent.Finished(JobResult.Failed(Failure(Failure.Kind.BAD_REQUEST, "That job ID was used for something else"))),
        ) { emit -> JobEvent.Finished(work(request) { emit(JobEvent.Progress(it)) }) }

    override fun cancel(jobId: String) = runs.cancel(jobId, JobEvent.Finished(JobResult.Cancelled))
}
