package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * What every caller of [PriceStorePort] relies on, run against the fake and the real adapter. A behaviour goes here,
 * never in one subclass. `runBlocking`: `runTest`'s virtual time would fire the deadline of a real adapter.
 */
abstract class PriceStoreContract {
    /** An empty store, created once per test. */
    protected abstract fun store(): PriceStorePort

    private val store: PriceStorePort by lazy { store() }

    private fun <T> StoreResult<T>.ok(): T =
        when (this) {
            is StoreResult.Ok -> value
            is StoreResult.Failed -> error("Expected Ok, got $error")
        }

    private suspend fun added(price: ModelPrice): ModelPrice = store.add(price).ok()

    @Test
    fun `a price with every rate comes back as stored`() =
        runBlocking {
            val key = TestPrices.KEY.copy(tier = ServiceTier.reported("priority+geo-us"))
            val price = TestPrices.price(1, key = key, from = TestPrices.NOW.plusSeconds(60), above = 100_000)

            assertEquals(price, added(price))
            assertEquals(listOf(price), store.loadAll().ok())
            assertEquals(Page(listOf(price), false), store.list(PageRequest()).ok())
        }

    @Test
    fun `absent rates stay absent, and a zero rate stays zero`() =
        runBlocking {
            val rates = Rates(TestPrices.rate("0.000001"), TestPrices.rate("0"), null, null, null)
            val price = TestPrices.price(1, rates = rates)

            assertEquals(price, added(price))
            assertEquals(listOf(price), store.loadAll().ok())
        }

    @Test
    fun `the largest numbers fit`() =
        runBlocking {
            val rate = TestPrices.rate("999999.999999")
            val price = TestPrices.price(1, above = Long.MAX_VALUE, rates = Rates(rate, rate, rate, rate, rate))

            assertEquals(price, added(price))
        }

    @Test
    fun `an instant keeps microseconds and loses the rest, as timestamptz does`() =
        runBlocking {
            val nanos = Instant.parse("2027-01-01T00:00:00.123456789Z")
            val micros = Instant.parse("2027-01-01T00:00:00.123456Z")

            val stored = added(TestPrices.price(1, from = nanos).copy(createdAt = nanos))

            assertEquals(micros, stored.effectiveFrom)
            assertEquals(micros, stored.createdAt)
            assertEquals(listOf(stored), store.loadAll().ok())
        }

    @Test
    fun `prices list ascending by ID in pages, whatever the order they came in`() =
        runBlocking {
            val prices = List(5) { TestPrices.price(it + 1L) }
            prices.shuffled().forEach { added(it) }

            val first = store.list(PageRequest(2)).ok()
            val second = store.list(PageRequest(2, prices[1].id.value)).ok()
            val third = store.list(PageRequest(2, prices[3].id.value)).ok()

            assertEquals(prices.take(2), first.items)
            assertTrue(first.hasMore)
            assertEquals(prices.subList(2, 4), second.items)
            assertTrue(second.hasMore)
            assertEquals(prices.drop(4), third.items)
            assertFalse(third.hasMore)
        }

    @Test
    fun `a page that exactly ends the list has no more, and an empty store is an empty page`() =
        runBlocking {
            assertEquals(Page(emptyList<ModelPrice>(), false), store.list(PageRequest()).ok())
            val prices = List(2) { added(TestPrices.price(it + 1L)) }

            assertEquals(Page(prices, false), store.list(PageRequest(2)).ok())
        }

    @Test
    fun `loadAll returns every row, past one page`() =
        runBlocking {
            val prices = List(PageRequest.MAX_LIMIT + 5) { added(TestPrices.price(it + 1L)) }

            assertEquals(prices.toSet(), store.loadAll().ok().toSet())
            assertEquals(prices.size, store.loadAll().ok().size)
        }

    @Test
    fun `two equal prices are both kept`() =
        runBlocking {
            added(TestPrices.price(1))
            added(TestPrices.price(2))

            assertEquals(2, store.loadAll().ok().size)
        }
}
