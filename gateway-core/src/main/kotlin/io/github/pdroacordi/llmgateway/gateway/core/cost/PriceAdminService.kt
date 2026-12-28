package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.request.UuidV7Generator
import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Instant

data class NewPrice(
    val key: PriceKey,
    val aboveInputTokens: TokenCount,
    /** Null means now. */
    val effectiveFrom: Instant?,
    val rates: Rates,
)

/** [inEffect] is this replica's view, null until it has loaded a catalog. */
data class ListedPrice(
    val price: ModelPrice,
    val inEffect: Boolean?,
)

/** The admin API's use cases. IDs and times come from here, so the database generates nothing. */
class PriceAdminService(
    private val store: PriceStorePort,
    private val book: PriceBook,
    private val ids: UuidV7Generator,
    private val clock: Clock,
) {
    /** No start lies in the past: that would change what calls already billed should have cost (ADR-COST-01-006). */
    suspend fun add(new: NewPrice): StoreResult<ListedPrice> {
        val now = clock.instant()
        val from = new.effectiveFrom ?: now
        if (from.isBefore(now)) return StoreResult.Failed(GatewayError.InvalidRequest.effectiveFromInvalid)
        val price = ModelPrice(PriceId(ids.next()), new.key, new.aboveInputTokens, from, new.rates, now)
        return when (val stored = store.add(price)) {
            is StoreResult.Ok -> {
                refreshBook()
                StoreResult.Ok(listed(listOf(stored.value)).single())
            }

            is StoreResult.Failed -> {
                stored
            }
        }
    }

    // Its failure is not this call's: the row is stored, and a retry would add another. The periodic refresh reads the
    // same rows, so it picks the price up, or logs what still fails.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshBook() {
        try {
            book.refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
    }

    suspend fun list(page: PageRequest): StoreResult<Page<ListedPrice>> =
        when (val prices = store.list(page)) {
            is StoreResult.Ok -> StoreResult.Ok(Page(listed(prices.value.items), prices.value.hasMore))
            is StoreResult.Failed -> prices
        }

    // One catalog and one instant for all, so a page never shows two rows of a band in effect.
    private fun listed(prices: List<ModelPrice>): List<ListedPrice> {
        val catalog = book.catalog
        val now = clock.instant()
        return prices.map { price ->
            val justAbove = price.aboveInputTokens + TokenCount(1)
            ListedPrice(price, catalog?.let { it.inEffect(price.key, justAbove, now)?.id == price.id })
        }
    }
}
