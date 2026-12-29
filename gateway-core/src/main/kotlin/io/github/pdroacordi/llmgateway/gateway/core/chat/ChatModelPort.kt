package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.flow.Flow

/** One provider call. Grows by field, so the port signature does not change. Adapters ignore [team]. */
data class ChatCall(
    val requestId: RequestId,
    val team: TeamId,
    val deployment: Deployment,
    val request: ChatRequest,
)

sealed interface ProviderResult {
    /**
     * [usage] is null when the provider omitted it. [endKnown] is false when the adapter gave the client a finish
     * reason for one it did not know or did not get, so the answer may be cut.
     */
    data class Completed(
        val completion: ChatCompletion,
        val usage: Usage?,
        val endKnown: Boolean = true,
    ) : ProviderResult

    data class Failed(
        val failure: ProviderFailure,
    ) : ProviderResult
}

/** One port per capability; only adapters see a provider's types. */
interface ChatModelPort {
    /** Never throws for an expected failure. Cancellation of the caller cancels the upstream call. */
    suspend fun complete(call: ChatCall): ProviderResult

    /**
     * Cold: the call starts on collection, and cancelling the collector cancels it. An expected failure is a
     * [ProviderStreamEvent.Failed], never an exception, at any point in the stream.
     */
    fun stream(call: ChatCall): Flow<ProviderStreamEvent>
}
