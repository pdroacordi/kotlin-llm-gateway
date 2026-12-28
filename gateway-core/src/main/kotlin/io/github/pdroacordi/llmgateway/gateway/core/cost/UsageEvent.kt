package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import java.time.Instant

/** Which provider call of a request, from 0. RTE-02 gives each attempt the next one. */
@JvmInline
value class CallIndex(
    val value: Int,
) {
    init {
        // The ledger keeps it in a smallint.
        require(value in 0..Short.MAX_VALUE) { "A call index is 0 to ${Short.MAX_VALUE}." }
    }

    companion object {
        val FIRST = CallIndex(0)
    }
}

/** The ledger's key: a second event with the same one changes nothing (ADR-025). */
data class UsageEventId(
    val request: RequestId,
    val call: CallIndex,
)

enum class CallOperation { CHAT, EMBEDDINGS }

enum class CallOutcome { ANSWERED, FAILED, CANCELLED, CRASHED }

/** What is known of a call before it ends. */
data class MeteredCall(
    val id: UsageEventId,
    val team: TeamId,
    val operation: CallOperation,
    val deployment: Deployment,
)

/** One provider call that was billed or may have been. Holds no text of a prompt or reply. */
data class UsageEvent(
    val call: MeteredCall,
    val outcome: CallOutcome,
    val responseModel: ModelName?,
    /** Null: nobody knows. Then [cost] is `Unpriced(USAGE_UNKNOWN)`. */
    val usage: Usage?,
    val cost: CallCost,
    val endedAt: Instant,
)
