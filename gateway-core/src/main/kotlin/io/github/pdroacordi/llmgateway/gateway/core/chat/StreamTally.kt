package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The state machine behind `ChatCompletionService.stream` (GW-02 section 5), which holds counts and never text. A
 * terminal outcome beats a late cancellation: the provider's answer is then complete and its usage known. Build it just
 * before the port call: the time to the first chunk runs from here.
 */
class StreamTally(
    private val request: ChatRequest,
    private val deployment: Deployment,
    private val estimator: UsageEstimator,
    time: TimeSource,
    private val price: (Usage) -> CallCost,
) {
    private val calledAt = time.markNow()
    private val askedForUsage = request.streamOptions?.includeUsage == true
    private val characters = mutableMapOf<Int, Long>()
    private val finishReasons = sortedMapOf<Int, FinishReason?>()
    private var timeToFirstChunk: Duration? = null
    private var providerUsage: Usage? = null
    private var last: ChatChunk? = null
    private var started = false
    private var chunks = 0
    private var outcome: StreamOutcome? = null

    /** False until a terminal event was handled. */
    val ended: Boolean get() = outcome != null

    fun on(event: ProviderStreamEvent): List<ChatStreamEvent> {
        if (ended) return emptyList()
        return when (event) {
            is ProviderStreamEvent.Chunk -> chunk(event.chunk)
            ProviderStreamEvent.Completed -> completed()
            is ProviderStreamEvent.Failed -> failed(event.failure)
        }
    }

    fun summary(cancelled: Boolean): StreamSummary {
        val ending = outcome ?: if (cancelled) StreamOutcome.Cancelled else StreamOutcome.Crashed
        return StreamSummary(
            deployment = deployment,
            outcome = ending,
            usage = usage(),
            started = started,
            chunks = chunks,
            responseId = last?.id?.ifBlank { null },
            responseModel = last?.model,
            finishReasons = finishReasons.values.toList(),
            timeToFirstChunk = timeToFirstChunk,
        )
    }

    private fun chunk(chunk: ChatChunk): List<ChatStreamEvent> {
        chunk.choices.forEach(::count)
        chunk.usage?.let { providerUsage = it }
        return when {
            chunk.choices.isEmpty() && chunk.usage != null && !askedForUsage -> {
                emptyList()
            }

            started -> {
                listOf(forward(chunk))
            }

            else -> {
                started = true
                listOf(ChatStreamEvent.Started(deployment), forward(chunk))
            }
        }
    }

    private fun count(choice: ChunkChoice) {
        val output =
            choice.delta.content
                .orEmpty()
                .length
                .toLong() + toolCallCharacters(choice.delta.extras)
        characters.merge(choice.index, output, Long::plus)
        finishReasons[choice.index] = choice.finishReason ?: finishReasons[choice.index]
        if (output > 0 && timeToFirstChunk == null) timeToFirstChunk = calledAt.elapsedNow()
    }

    private fun forward(chunk: ChatChunk): ChatStreamEvent {
        last = chunk
        chunks++
        return ChatStreamEvent.Chunk(chunk, chunk.usage?.let(price))
    }

    private fun completed(): List<ChatStreamEvent> {
        val latest = last ?: return failed(ProviderFailure.UpstreamError)
        outcome = StreamOutcome.Completed
        val usage = usage()
        val done = ChatStreamEvent.Completed(usage)
        val synthesise = askedForUsage && providerUsage == null
        return if (synthesise) {
            listOf(forward(ChatChunk(latest.id, latest.created, latest.model, emptyList(), usage)), done)
        } else {
            listOf(done)
        }
    }

    private fun failed(failure: ProviderFailure): List<ChatStreamEvent> {
        outcome = StreamOutcome.Failed(failure)
        return listOf(ChatStreamEvent.Failed(failure))
    }

    private fun usage(): Usage = providerUsage ?: estimator.estimate(request, characters.values)
}
