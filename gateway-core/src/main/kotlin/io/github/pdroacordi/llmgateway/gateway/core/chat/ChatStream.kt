package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import kotlin.time.Duration

/** Zero or more [Chunk], then exactly one terminal event, then the flow completes (ADR-019). */
sealed interface ProviderStreamEvent {
    data class Chunk(
        val chunk: ChatChunk,
    ) : ProviderStreamEvent

    data object Completed : ProviderStreamEvent

    data class Failed(
        val failure: ProviderFailure,
    ) : ProviderStreamEvent
}

sealed interface ChatStreamEvent {
    /** The first chunk is in hand: the last moment a status or header can change. */
    data class Started(
        val deployment: Deployment,
    ) : ChatStreamEvent

    data class Chunk(
        val chunk: ChatChunk,
        /** Of the usage in [chunk]; null exactly when it has none. */
        val cost: CallCost? = null,
    ) : ChatStreamEvent

    data class Completed(
        val usage: Usage,
    ) : ChatStreamEvent

    data class Failed(
        val failure: ProviderFailure,
    ) : ChatStreamEvent
}

sealed interface StreamOutcome {
    data object Completed : StreamOutcome

    data class Failed(
        val failure: ProviderFailure,
    ) : StreamOutcome

    data object Cancelled : StreamOutcome

    /** An exception left the flow: a bug, logged by whoever caught it. */
    data object Crashed : StreamOutcome
}

/**
 * Reported exactly once per stream, whatever ended it. [usage] is estimated unless the provider reported it.
 * [responseId] and [responseModel] are the latest forwarded chunk's. [finishReasons] has one entry per choice index
 * seen, in order; null: the reason never arrived. [timeToFirstChunk] runs from the port call to the first content or
 * tool-call text, so it is not the `ttftMs` of the stream log (ADR-OBS-01-004).
 */
data class StreamSummary(
    val deployment: Deployment,
    val outcome: StreamOutcome,
    val usage: Usage,
    val started: Boolean,
    val chunks: Int,
    val responseId: String?,
    val responseModel: ModelName?,
    val finishReasons: List<FinishReason?>,
    val timeToFirstChunk: Duration?,
)
