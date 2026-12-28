package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult

/** Never throws for an expected failure: an outage is a `Failed` with `PriceStoreUnavailable`. */
interface PriceStorePort {
    /** Returns the row as stored: times keep microseconds. */
    suspend fun add(price: ModelPrice): StoreResult<ModelPrice>

    /** Ascending by ID. */
    suspend fun list(page: PageRequest): StoreResult<Page<ModelPrice>>

    /** Every row, in no order: the catalog holds them all in memory. */
    suspend fun loadAll(): StoreResult<List<ModelPrice>>
}
