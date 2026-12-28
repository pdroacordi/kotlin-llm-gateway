package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentSkipListMap

/** The fake of [PriceStorePort]; [PriceStoreContract] proves it equal to the real adapter (ADR-GW-04-010). */
class InMemoryPriceStore : PriceStorePort {
    // The text form sorts as Postgres sorts uuid: by unsigned bytes.
    private val rows = ConcurrentSkipListMap<String, ModelPrice>()

    /** False makes every operation fail as an outage does. */
    @Volatile
    var available: Boolean = true

    override suspend fun add(price: ModelPrice): StoreResult<ModelPrice> =
        whenAvailable {
            val stored =
                price.copy(effectiveFrom = price.effectiveFrom.stored(), createdAt = price.createdAt.stored())
            check(rows.putIfAbsent(stored.id.toString(), stored) == null) { "A price ID is used once" }
            stored
        }

    override suspend fun list(page: PageRequest): StoreResult<Page<ModelPrice>> =
        whenAvailable {
            val after = rows.tailMap(page.after?.toString().orEmpty(), false).values.toList()
            Page(after.take(page.limit), after.size > page.limit)
        }

    override suspend fun loadAll(): StoreResult<List<ModelPrice>> = whenAvailable { rows.values.toList() }

    private fun <T> whenAvailable(answer: () -> T): StoreResult<T> =
        if (available) StoreResult.Ok(answer()) else StoreResult.Failed(PriceStoreUnavailable)

    // timestamptz keeps microseconds.
    private fun Instant.stored(): Instant = truncatedTo(ChronoUnit.MICROS)
}
