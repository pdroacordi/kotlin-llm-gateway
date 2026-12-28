package io.github.pdroacordi.llmgateway.gateway.core.embedding

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelResolver
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.chat.UsageEstimator
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallIndex
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallMeter
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallOperation
import io.github.pdroacordi.llmgateway.gateway.core.cost.MeteredCall
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEventId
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
import kotlin.time.Duration

sealed interface EmbeddingOutcome {
    data class Answered(
        val deployment: Deployment,
        val list: EmbeddingList,
        val usage: Usage,
        val cost: CallCost,
    ) : EmbeddingOutcome

    data class Rejected(
        val error: GatewayError,
    ) : EmbeddingOutcome

    /** The edge owns the `Retry-After`, so it builds the error. */
    data object Busy : EmbeddingOutcome
}

/** One embedding call end to end: resolve, call the port, fill in usage. RTE-02 adds retries and fallback here. */
class EmbeddingService(
    private val resolver: ModelResolver,
    private val port: EmbeddingModelPort,
    private val estimator: UsageEstimator,
    private val meter: CallMeter,
) {
    suspend fun embed(
        requestId: RequestId,
        team: TeamId,
        request: EmbeddingRequest,
        trace: RequestTrace,
    ): EmbeddingOutcome {
        val deployment = resolver.resolve(request.model)
        val call = EmbeddingCall(requestId, team, deployment, request.input, request.extras)
        val event = UsageEventId(requestId, CallIndex.FIRST)
        val metered = MeteredCall(event, team, CallOperation.EMBEDDINGS, deployment)
        return trace.stage(Stage.Embeddings(deployment), ::stageResult) {
            // Inside the stage: a span that fails to end must not record the call a second time.
            meter.metering(metered) {
                when (val result = port.embed(call)) {
                    is EmbeddingResult.Embedded -> {
                        val usage = result.usage ?: estimator.estimate(request.input)
                        val cost = meter.answered(metered, usage, result.list.model)
                        EmbeddingOutcome.Answered(deployment, result.list, usage, cost)
                    }

                    is EmbeddingResult.Failed -> {
                        meter.failed(metered, result.failure)
                        EmbeddingOutcome.Rejected(result.failure)
                    }

                    // Nothing was sent.
                    EmbeddingResult.Busy -> {
                        EmbeddingOutcome.Busy
                    }

                    EmbeddingResult.Abandoned -> {
                        meter.abandoned(metered)
                        EmbeddingOutcome.Busy
                    }
                }
            }
        }
    }
}

private fun stageResult(outcome: EmbeddingOutcome): StageResult =
    when (outcome) {
        is EmbeddingOutcome.Answered -> StageResult(Ending.Passed, generation(outcome))

        is EmbeddingOutcome.Rejected -> StageResult(outcome.error.toEnding())

        // Only the code is read: the edge owns the Retry-After.
        EmbeddingOutcome.Busy -> StageResult(GatewayError.Overloaded(Duration.ZERO).toEnding())
    }

private fun generation(outcome: EmbeddingOutcome.Answered): Generation =
    Generation(
        responseId = null,
        responseModel = outcome.list.model,
        finishReasons = emptyList(),
        usage = outcome.usage,
    )
