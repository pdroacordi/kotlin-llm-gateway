package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import java.time.Instant
import kotlin.uuid.Uuid

/** Invented prices on mock models (ADR-COST-01-001). */
object TestPrices {
    val NOW: Instant = Instant.parse("2026-12-28T12:00:00.123456Z")
    val KEY = PriceKey(ProviderId("anthropic"), ModelName("mock-claude"), ServiceTier.STANDARD)

    /** COST-01 section 4's example. */
    val RATES = Rates(rate("3"), rate("15"), rate("0.30"), rate("3.75"), rate("6"))

    fun rate(usdPerMillion: String): RatePerToken =
        requireNotNull(RatePerToken.parseOrNull(usdPerMillion)) { "Not a rate: $usdPerMillion" }

    /** IDs sort as their numbers do. */
    fun id(number: Long): PriceId = PriceId(Uuid.fromLongs(number, Long.MIN_VALUE))

    fun price(
        id: Long,
        key: PriceKey = KEY,
        from: Instant = NOW,
        above: Long = 0,
        rates: Rates = RATES,
    ): ModelPrice = ModelPrice(id(id), key, TokenCount(above), from, rates, NOW)
}
