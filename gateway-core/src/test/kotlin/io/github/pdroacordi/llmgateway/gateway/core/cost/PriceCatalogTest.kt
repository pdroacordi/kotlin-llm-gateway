package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.KEY
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.NOW
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.price
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant

class PriceCatalogTest {
    private val later: Instant = NOW.plusSeconds(60)

    private fun List<ModelPrice>.at(
        instant: Instant = NOW,
        input: Long = 1,
        key: PriceKey = KEY,
    ): ModelPrice? = PriceCatalog(this).inEffect(key, TokenCount(input), instant)

    @Test
    fun `before the first start there is no price, and exactly at it there is`() {
        val first = price(1)

        assertNull(listOf(first).at(NOW.minusNanos(1)))
        assertEquals(first, listOf(first).at(NOW))
    }

    @Test
    fun `a future row waits, and takes over exactly at its start`() {
        val prices = listOf(price(1), price(2, from = later))

        assertEquals(prices[0], prices.at(later.minusNanos(1)))
        assertEquals(prices[1], prices.at(later))
    }

    @Test
    fun `the latest start wins, not the latest row`() {
        val prices = listOf(price(1, from = later), price(2, from = NOW))

        assertEquals(prices[0], prices.at(later))
    }

    @Test
    fun `equal starts give the later ID, whatever the list order`() {
        val prices = listOf(price(1), price(2), price(3))

        assertEquals(prices[2], prices.at())
        assertEquals(prices[2], prices.reversed().at())
    }

    @Test
    fun `a withdrawn increase never charges`() {
        val increase = price(2, from = later, rates = TestPrices.RATES.copy(input = TestPrices.rate("9")))
        val withdrawal = price(3, from = later)

        assertEquals(withdrawal, listOf(price(1), increase, withdrawal).at(later))
    }

    @Test
    fun `another case, a dated name and another provider do not match`() {
        val prices = listOf(price(1))

        assertNull(prices.at(key = KEY.copy(model = ModelName("Mock-claude"))))
        assertNull(prices.at(key = KEY.copy(model = ModelName("mock-claude-20261201"))))
        assertNull(prices.at(key = KEY.copy(provider = ProviderId("openai"))))
    }

    @Test
    fun `tiers are separate, with no fallback to standard`() {
        val priority = KEY.copy(tier = ServiceTier.reported("priority"))
        val prices = listOf(price(1), price(2, key = priority))

        assertEquals(prices[0], prices.at())
        assertEquals(prices[1], prices.at(key = priority))
        assertNull(prices.at(key = KEY.copy(tier = ServiceTier.UNRECOGNISED)))
    }

    @Test
    fun `a threshold applies strictly over it`() {
        val prices = listOf(price(2, above = 100_000), price(1))

        assertEquals(prices[1], prices.at(input = 100_000))
        assertEquals(prices[0], prices.at(input = 100_001))
    }

    @Test
    fun `the highest threshold below the input wins, even with an older start`() {
        val prices = listOf(price(1, above = 100), price(2, above = 200), price(3, from = later), price(4, above = 300))

        assertEquals(prices[1], prices.at(later, input = 250))
    }

    @Test
    fun `a higher band not yet in effect falls back to the base`() {
        val prices = listOf(price(1), price(2, above = 100, from = later))

        assertEquals(prices[0], prices.at(NOW, input = 101))
        assertEquals(prices[1], prices.at(later, input = 101))
    }

    @Test
    fun `zero input uses the base`() {
        val prices = listOf(price(1), price(2, above = 1))

        assertEquals(prices[0], prices.at(input = 0))
    }
}
