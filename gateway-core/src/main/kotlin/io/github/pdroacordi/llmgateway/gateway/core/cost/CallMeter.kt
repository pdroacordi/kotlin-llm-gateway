package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamOutcome
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamSummary
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.time.Clock

/**
 * Prices each provider call and reports it once, if it was billed or may have been (COST-02 section 5). Nothing here
 * suspends or does I/O, so it runs in the `finally` of a cancelled call.
 */
class CallMeter(
    private val calculator: CostCalculator,
    private val sink: UsageSink,
    private val clock: Clock,
) {
    /** For a stream's usage chunk. Records nothing. */
    fun price(
        call: MeteredCall,
        usage: Usage,
    ): CallCost = calculator.cost(call.deployment, usage, call.id.request.receivedAt)

    /** Returns the cost it recorded. */
    fun answered(
        call: MeteredCall,
        usage: Usage,
        responseModel: ModelName?,
    ): CallCost = used(call, CallOutcome.ANSWERED, usage, responseModel)

    fun failed(
        call: MeteredCall,
        failure: ProviderFailure,
    ) {
        if (failure.mayHaveBilled) unknown(call, CallOutcome.FAILED)
    }

    /** The request was sent and the gateway dropped the reply, so the provider may have billed. */
    fun abandoned(call: MeteredCall) {
        unknown(call, CallOutcome.FAILED)
    }

    fun streamed(
        call: MeteredCall,
        summary: StreamSummary,
    ) {
        val outcome = summary.outcome
        when {
            // An estimate counts only for a stream that started: a refused one has input tokens too.
            summary.started || !summary.usage.estimated -> {
                used(call, outcome.toCallOutcome(), summary.usage, summary.responseModel)
            }

            outcome is StreamOutcome.Failed -> {
                failed(call, outcome.failure)
            }

            else -> {
                unknown(call, outcome.toCallOutcome())
            }
        }
    }

    /**
     * Runs [block], and records a call that ends by cancellation or a bug. Catches neither. [block] reports every other
     * ending itself, as its last act: an exception after that would record the call twice.
     */
    suspend inline fun <T> metering(
        call: MeteredCall,
        block: () -> T,
    ): T {
        var ended = false
        try {
            return block().also { ended = true }
        } finally {
            if (!ended) interrupted(call, cancelled = !currentCoroutineContext().isActive)
        }
    }

    @PublishedApi
    internal fun interrupted(
        call: MeteredCall,
        cancelled: Boolean,
    ) {
        unknown(call, if (cancelled) CallOutcome.CANCELLED else CallOutcome.CRASHED)
    }

    private fun used(
        call: MeteredCall,
        outcome: CallOutcome,
        usage: Usage,
        responseModel: ModelName?,
    ): CallCost {
        val cost = price(call, usage)
        record(call, outcome, usage.copy(extras = JsonValue.Object.EMPTY), responseModel, cost)
        return cost
    }

    private fun unknown(
        call: MeteredCall,
        outcome: CallOutcome,
    ) {
        record(call, outcome, null, null, CallCost.Unpriced(UnpricedReason.USAGE_UNKNOWN))
    }

    private fun record(
        call: MeteredCall,
        outcome: CallOutcome,
        usage: Usage?,
        responseModel: ModelName?,
        cost: CallCost,
    ) {
        val deployment = call.deployment.copy(model = call.deployment.model.keepable())
        val event =
            UsageEvent(
                call.copy(deployment = deployment),
                outcome,
                responseModel?.keepable(),
                usage,
                cost,
                clock.instant(),
            )
        sink.record(event)
    }

    // The form a price can have, so a priced event always keeps its name. It bounds an event in memory and keeps out
    // NUL, which Postgres text refuses.
    private fun ModelName.keepable(): ModelName = if (KEEPABLE.matches(value)) this else UNRECOGNISED

    private companion object {
        val KEEPABLE = Regex("[!-~]{1,256}")
        val UNRECOGNISED = ModelName("unrecognised")
    }
}

private fun StreamOutcome.toCallOutcome(): CallOutcome =
    when (this) {
        StreamOutcome.Completed -> CallOutcome.ANSWERED
        is StreamOutcome.Failed -> CallOutcome.FAILED
        StreamOutcome.Cancelled -> CallOutcome.CANCELLED
        StreamOutcome.Crashed -> CallOutcome.CRASHED
    }
