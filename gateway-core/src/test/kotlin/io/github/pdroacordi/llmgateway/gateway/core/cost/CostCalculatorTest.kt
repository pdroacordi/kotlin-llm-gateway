package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.KEY
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.NOW
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.RATES
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.price
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.rate
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CostCalculatorTest {
    private val deployment = Deployment(DeploymentId("a"), KEY.provider, KEY.model)

    private fun usage(
        input: Long = 0,
        output: Long = 0,
        cached: Long? = null,
        writes: Long = 0,
        long: Long? = null,
    ): Usage {
        val billing = BillingDetail(TokenCount(writes), long?.let(::TokenCount), TokenCount(0), ServiceTier.STANDARD)
        return Usage(TokenCount(input), TokenCount(output), cached?.let(::TokenCount), billing = billing)
    }

    private fun Usage.billed(change: BillingDetail.() -> BillingDetail): Usage = copy(billing = billing.change())

    private fun cost(
        usage: Usage,
        rates: Rates = RATES,
    ): CallCost = CostCalculator { PriceCatalog(listOf(price(1, rates = rates))) }.cost(deployment, usage, NOW)

    private fun assertPriced(
        picoUsd: Long,
        usage: Usage,
        rates: Rates = RATES,
    ) {
        assertEquals(CallCost.Priced(Cost(picoUsd), price(1, rates = rates)), cost(usage, rates))
    }

    private fun assertUnpriced(
        reason: UnpricedReason,
        usage: Usage,
        rates: Rates = RATES,
    ) {
        assertEquals(CallCost.Unpriced(reason), cost(usage, rates))
    }

    @Test
    fun `the spec's worked example is 891 000 000 pico-USD`() {
        assertPriced(891_000_000, usage(input = 100, output = 40, cached = 20, writes = 30, long = 10))
    }

    @Test
    fun `cached tokens are not also charged as input`() {
        assertPriced(3_000_000, usage(input = 10, cached = 10))
    }

    @Test
    fun `no cached count means none`() {
        assertPriced(30_000_000, usage(input = 10), RATES.copy(cacheRead = null))
    }

    @Test
    fun `a catalog not loaded has its own reason`() {
        val calculator = CostCalculator { null }

        val expected = CallCost.Unpriced(UnpricedReason.CATALOG_NOT_LOADED)
        assertEquals(expected, calculator.cost(deployment, usage(input = 1), NOW))
    }

    @Test
    fun `no row in effect is NO_PRICE - a tier, an instant and an empty catalog`() {
        assertUnpriced(
            UnpricedReason.NO_PRICE,
            usage(input = 1).billed { copy(tier = ServiceTier.reported("priority")) },
        )
        val before = CostCalculator { PriceCatalog(listOf(price(1))) }
        val noPrice = CallCost.Unpriced(UnpricedReason.NO_PRICE)
        assertEquals(noPrice, before.cost(deployment, usage(input = 1), NOW.minusSeconds(1)))
        assertEquals(noPrice, CostCalculator { PriceCatalog(emptyList()) }.cost(deployment, usage(input = 1), NOW))
    }

    @Test
    fun `the input that picks the band counts cached and written tokens`() {
        val high = price(2, above = 100, rates = RATES.copy(input = rate("6")))
        val calculator = CostCalculator { PriceCatalog(listOf(price(1), high)) }

        val cost = calculator.cost(deployment, usage(input = 101, cached = 100), NOW)

        assertEquals(CallCost.Priced(Cost(6_000_000 + 100 * 300_000), high), cost)
    }

    @Test
    fun `cache reads with no rate are NO_RATE`() {
        assertUnpriced(UnpricedReason.NO_RATE, usage(input = 2, cached = 1), RATES.copy(cacheRead = null))
    }

    @Test
    fun `a known split needs a rate only for the lifetimes used`() {
        val noShort = RATES.copy(cacheWrite = null)
        val noLong = RATES.copy(cacheWriteLong = null)

        assertUnpriced(UnpricedReason.NO_RATE, usage(input = 2, writes = 2, long = 1), noShort)
        assertUnpriced(UnpricedReason.NO_RATE, usage(input = 2, writes = 2, long = 1), noLong)
        assertPriced(12_000_000, usage(input = 2, writes = 2, long = 2), noShort)
        assertPriced(7_500_000, usage(input = 2, writes = 2, long = 0), noLong)
    }

    @Test
    fun `an unknown split takes one rate, or two equal ones, and refuses two different ones`() {
        val writes = usage(input = 2, writes = 2)

        assertPriced(7_500_000, writes, RATES.copy(cacheWriteLong = null))
        assertPriced(7_500_000, writes, RATES.copy(cacheWriteLong = rate("3.75")))
        assertUnpriced(UnpricedReason.CACHE_TTL_UNKNOWN, writes)
        assertUnpriced(UnpricedReason.NO_RATE, writes, RATES.copy(cacheWrite = null))
    }

    @Test
    fun `an unknown split with no writes needs no write rate`() {
        assertPriced(6_000_000, usage(input = 2), RATES.copy(cacheWrite = null, cacheWriteLong = null))
        assertPriced(6_000_000, usage(input = 2))
    }

    @Test
    fun `audio tokens are unpriced`() {
        assertUnpriced(UnpricedReason.AUDIO_TOKENS, usage(input = 2).billed { copy(audioTokens = TokenCount(1)) })
    }

    @Test
    fun `counts that contradict each other are INCONSISTENT_USAGE`() {
        assertUnpriced(UnpricedReason.INCONSISTENT_USAGE, usage(input = 1, cached = 2))
        assertUnpriced(UnpricedReason.INCONSISTENT_USAGE, usage(input = 2, cached = 1, writes = 2, long = 0))
        assertUnpriced(UnpricedReason.INCONSISTENT_USAGE, usage(input = 2, writes = 1, long = 2))
        assertUnpriced(
            UnpricedReason.INCONSISTENT_USAGE,
            usage(input = Long.MAX_VALUE, cached = Long.MAX_VALUE, writes = Long.MAX_VALUE, long = 0),
        )
    }

    @Test
    fun `a contradiction is reported before a missing price`() {
        val calculator = CostCalculator { PriceCatalog(emptyList()) }

        val expected = CallCost.Unpriced(UnpricedReason.INCONSISTENT_USAGE)
        assertEquals(expected, calculator.cost(deployment, usage(input = 1, cached = 2), NOW))
    }

    @Test
    fun `an explicit zero rate is a price of 0`() {
        assertPriced(0, usage(input = 10), RATES.copy(input = rate("0")))
    }

    @Test
    fun `reasoning tokens in extras change nothing`() {
        val reasoning = JsonValue.Object(mapOf("reasoning_tokens" to JsonValue.Number("7")))
        val extras = JsonValue.Object(mapOf("completion_tokens_details" to reasoning))

        assertPriced(150_000_000, usage(output = 10).copy(extras = extras))
    }

    @Test
    fun `the largest counts give OVERFLOW`() {
        assertUnpriced(UnpricedReason.OVERFLOW, usage(input = Long.MAX_VALUE, output = Long.MAX_VALUE))
    }

    @Test
    fun `the largest sum that fits is priced, and one more is not`() {
        val onePico = Rates(rate("0.000001"), rate("0.000001"), null, null, null)

        assertPriced(Long.MAX_VALUE, usage(input = Long.MAX_VALUE - 1, output = 1), onePico)
        assertUnpriced(UnpricedReason.OVERFLOW, usage(input = Long.MAX_VALUE, output = 1), onePico)
    }
}
