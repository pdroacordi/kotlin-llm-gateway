package io.github.pdroacordi.llmgateway.gateway.core.trace

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheFinding
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.error.toReply
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import kotlin.time.Duration
import kotlin.uuid.Uuid

data class StageResult(
    val ending: Ending,
    val generation: Generation? = null,
    /** Of [Stage.RateLimit]. */
    val admission: Admission? = null,
    /** Of [Stage.CacheLookup]. */
    val cache: CacheFinding? = null,
)

sealed interface Ending {
    data object Passed : Ending

    /** Status and code of the ADR-015 reply. */
    data class Failed(
        val status: Int,
        val code: String,
    ) : Ending

    data object Cancelled : Ending

    data object Crashed : Ending
}

/** [finishReasons] is by choice index; null: the reason never arrived. */
data class Generation(
    val responseId: String?,
    val responseModel: ModelName?,
    val finishReasons: List<FinishReason?>,
    val usage: Usage?,
    val timeToFirstChunk: Duration? = null,
)

// Only a reply's message holds the ID, and it is dropped here.
private val NO_REQUEST = RequestId(Uuid.NIL)

fun GatewayError.toEnding(): Ending.Failed {
    val reply = toReply(NO_REQUEST)
    return Ending.Failed(reply.status, reply.code ?: reply.type)
}
