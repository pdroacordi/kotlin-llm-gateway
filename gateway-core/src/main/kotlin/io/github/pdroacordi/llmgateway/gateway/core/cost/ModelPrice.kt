package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import java.time.Instant
import kotlin.uuid.Uuid

@JvmInline
value class PriceId(
    val value: Uuid,
) {
    override fun toString(): String = value.toString()
}

/** A null rate is unknown, not free: a call that needs it is unpriced. */
data class Rates(
    val input: RatePerToken,
    val output: RatePerToken,
    val cacheRead: RatePerToken?,
    /** The provider's default lifetime. */
    val cacheWrite: RatePerToken?,
    /** The provider's longer lifetime. */
    val cacheWriteLong: RatePerToken?,
)

/** Matched exactly: no pattern, alias or stripped date (ADR-COST-01-005). */
data class PriceKey(
    val provider: ProviderId,
    val model: ModelName,
    val tier: ServiceTier,
)

/** One line of a provider's price table from [effectiveFrom] on. Never changed or removed (ADR-COST-01-006). */
data class ModelPrice(
    val id: PriceId,
    val key: PriceKey,
    /** Applies when the call's input is strictly over it. */
    val aboveInputTokens: TokenCount,
    val effectiveFrom: Instant,
    val rates: Rates,
    val createdAt: Instant,
)
