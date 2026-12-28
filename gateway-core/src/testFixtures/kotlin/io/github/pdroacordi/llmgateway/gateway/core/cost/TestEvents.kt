package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage

/** Events of [TestCalls]. */
object TestEvents {
    private val ENDED_AT = TestCalls.RECEIVED_AT.plusNanos(1_234_567_891)

    fun cost(picoUsd: Long): CallCost = CallCost.Priced(Cost(picoUsd), TestPrices.price(1))

    fun priced(number: Long): UsageEvent =
        UsageEvent(
            TestCalls.call(number),
            CallOutcome.ANSWERED,
            ModelName("mock-claude-2026"),
            Usage(TokenCount(100), TokenCount(40)),
            cost(900_000_000),
            ENDED_AT,
        )

    fun unknown(number: Long): UsageEvent =
        UsageEvent(
            TestCalls.call(number),
            CallOutcome.CANCELLED,
            null,
            null,
            CallCost.Unpriced(UnpricedReason.USAGE_UNKNOWN),
            ENDED_AT,
        )
}
