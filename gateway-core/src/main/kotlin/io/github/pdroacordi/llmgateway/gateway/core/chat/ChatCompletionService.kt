package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Generation
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.toEnding
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlin.time.TimeSource

sealed interface ChatOutcome {
    data class Answered(
        val deployment: Deployment,
        val completion: ChatCompletion,
        val usage: Usage,
    ) : ChatOutcome

    data class Rejected(
        val error: GatewayError,
    ) : ChatOutcome
}

/**
 * One chat call end to end: resolve, call the port, fill in usage. RTE-02 adds retries and fallback here, inside the
 * model-call span. [time] measures a stream's time to first chunk.
 */
class ChatCompletionService(
    private val resolver: ModelResolver,
    private val port: ChatModelPort,
    private val estimator: UsageEstimator,
    private val time: TimeSource,
) {
    suspend fun complete(
        requestId: RequestId,
        team: TeamId,
        request: ChatRequest,
        trace: RequestTrace,
    ): ChatOutcome {
        val deployment = resolver.resolve(request.model)
        return trace.stage(Stage.Chat(deployment, stream = false), ::stageResult) {
            when (val result = port.complete(ChatCall(requestId, team, deployment, request))) {
                is ProviderResult.Completed -> {
                    val usage = result.usage ?: estimator.estimate(request, result.completion)
                    ChatOutcome.Answered(deployment, result.completion, usage)
                }

                is ProviderResult.Failed -> {
                    ChatOutcome.Rejected(result.failure)
                }
            }
        }
    }

    /** Cold. [onEnd] must not suspend: it can run in a cancelled coroutine. */
    fun stream(
        requestId: RequestId,
        team: TeamId,
        request: ChatRequest,
        trace: RequestTrace,
        onEnd: (StreamSummary) -> Unit = {},
    ): Flow<ChatStreamEvent> =
        flow {
            val deployment = resolver.resolve(request.model)
            val span = trace.begin(Stage.Chat(deployment, stream = true))
            val tally = StreamTally(request, deployment, estimator, time)
            try {
                port.stream(ChatCall(requestId, team, deployment, request)).collect { event ->
                    tally.on(event).forEach { emit(it) }
                }
                // Otherwise the response would be an empty 200: no event ever reaches the frames.
                check(tally.ended) { "The port ended a stream with no terminal event." }
            } finally {
                // Recorded, never caught: a cancellation propagates unchanged.
                val summary = tally.summary(cancelled = !currentCoroutineContext().isActive)
                // Before onEnd, so one that throws cannot lose the span.
                span.end(stageResult(summary))
                onEnd(summary)
            }
        }
}

private fun stageResult(outcome: ChatOutcome): StageResult =
    when (outcome) {
        is ChatOutcome.Answered -> StageResult(Ending.Passed, generation(outcome.completion, outcome.usage))
        is ChatOutcome.Rejected -> StageResult(outcome.error.toEnding())
    }

private fun generation(
    completion: ChatCompletion,
    usage: Usage,
): Generation =
    Generation(
        responseId = completion.id.ifBlank { null },
        responseModel = completion.model,
        finishReasons = completion.choices.sortedBy { it.index }.map { it.finishReason },
        usage = usage,
    )

private fun stageResult(summary: StreamSummary): StageResult {
    val ending =
        when (val outcome = summary.outcome) {
            StreamOutcome.Completed -> Ending.Passed
            is StreamOutcome.Failed -> outcome.failure.toEnding()
            StreamOutcome.Cancelled -> Ending.Cancelled
            StreamOutcome.Crashed -> Ending.Crashed
        }
    val generation =
        Generation(
            responseId = summary.responseId,
            responseModel = summary.responseModel,
            finishReasons = summary.finishReasons,
            // An estimate for a stream that never started would suggest that the provider worked.
            usage = summary.usage.takeIf { summary.started || !it.estimated },
            timeToFirstChunk = summary.timeToFirstChunk,
        )
    return StageResult(ending, generation)
}
