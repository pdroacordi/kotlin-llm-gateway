package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheDirectives
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheLookup
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheStatus
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCache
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlin.time.Duration
import kotlin.time.TimeSource

sealed interface ChatOutcome {
    data class Answered(
        val deployment: Deployment,
        val completion: ChatCompletion,
        val usage: Usage,
        val cost: CallCost,
        /** Null: the cache had no part in it. */
        val cache: CacheStatus? = null,
    ) : ChatOutcome

    /** A stored reply, [age] old. No provider was called, so there is nothing to price. */
    data class Replayed(
        val reply: CachedReply,
        val age: Duration,
    ) : ChatOutcome

    data class Rejected(
        val error: GatewayError,
    ) : ChatOutcome
}

/**
 * One chat call end to end: resolve, ask the cache, call the port, fill in usage. RTE-02 adds retries and fallback
 * here, inside the model-call span, each attempt with its own `CallIndex`. [time] measures a stream's time to first
 * chunk.
 */
class ChatCompletionService(
    private val resolver: ModelResolver,
    private val port: ChatModelPort,
    private val estimator: UsageEstimator,
    private val time: TimeSource,
    private val meter: CallMeter,
    private val cache: ResponseCache,
) {
    suspend fun complete(
        requestId: RequestId,
        team: TeamId,
        request: ChatRequest,
        trace: RequestTrace,
        directives: CacheDirectives = CacheDirectives(),
    ): ChatOutcome {
        val call = ChatCall(requestId, team, resolver.resolve(request.model), request)
        val lookup = cache.lookup(call, directives, trace)
        if (lookup is CacheLookup.Hit) return ChatOutcome.Replayed(lookup.reply, lookup.age)
        val answer = ask(call, trace)
        // Past the span and the event: a bug in the cache must not make the call end twice.
        answer.completed?.let { cache.offer(call, lookup, it) }
        return when (val outcome = answer.outcome) {
            is ChatOutcome.Answered -> outcome.copy(cache = lookup.status())
            else -> outcome
        }
    }

    private class Answer(
        val outcome: ChatOutcome,
        val stage: StageResult,
        val completed: ProviderResult.Completed? = null,
    )

    private suspend fun ask(
        call: ChatCall,
        trace: RequestTrace,
    ): Answer {
        val metered = meteredCall(call.requestId, call.team, call.deployment)
        return trace.stage(Stage.Chat(call.deployment, stream = false), Answer::stage) {
            // Inside the stage: a span that fails to end must not record the call a second time.
            meter.metering(metered) {
                when (val result = port.complete(call)) {
                    is ProviderResult.Completed -> {
                        val usage = result.usage ?: estimator.estimate(call.request, result.completion)
                        val cost = meter.answered(metered, usage, result.completion.model)
                        Answer(
                            ChatOutcome.Answered(call.deployment, result.completion, usage, cost),
                            StageResult(Ending.Passed, generation(result.completion, usage)),
                            result,
                        )
                    }

                    is ProviderResult.Failed -> {
                        meter.failed(metered, result.failure)
                        Answer(ChatOutcome.Rejected(result.failure), StageResult(result.failure.toEnding()))
                    }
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
            val metered = meteredCall(requestId, team, deployment)
            val span = trace.begin(Stage.Chat(deployment, stream = true))
            val tally = StreamTally(request, deployment, estimator, time) { meter.price(metered, it) }
            try {
                port.stream(ChatCall(requestId, team, deployment, request)).collect { event ->
                    tally.on(event).forEach { emit(it) }
                }
                // Otherwise the response would be an empty 200: no event ever reaches the frames.
                check(tally.ended) { "The port ended a stream with no terminal event." }
            } finally {
                // Recorded, never caught: a cancellation propagates unchanged.
                val summary = tally.summary(cancelled = !currentCoroutineContext().isActive)
                // The event first: the span's end and onEnd may throw, and neither may cost the other two.
                meter.streamed(metered, summary)
                try {
                    span.end(stageResult(summary))
                } finally {
                    onEnd(summary)
                }
            }
        }
}

private fun meteredCall(
    requestId: RequestId,
    team: TeamId,
    deployment: Deployment,
): MeteredCall = MeteredCall(UsageEventId(requestId, CallIndex.FIRST), team, CallOperation.CHAT, deployment)

private fun CacheLookup.status(): CacheStatus? =
    when (this) {
        is CacheLookup.Miss -> CacheStatus.MISS
        is CacheLookup.Bypassed -> CacheStatus.BYPASS
        is CacheLookup.Hit, CacheLookup.Off -> null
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
