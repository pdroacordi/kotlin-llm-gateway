package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The catalog in use. A failed refresh keeps the last one, however old (ADR-COST-01-007). */
class PriceBook(
    private val store: PriceStorePort,
) {
    /** Null until the first load. */
    @Volatile
    var catalog: PriceCatalog? = null
        private set

    // A load that began before an insert must not publish after the load that followed it.
    private val oneAtATime = Mutex()

    /** False on an outage. */
    suspend fun refresh(): Boolean =
        oneAtATime.withLock {
            when (val rows = store.loadAll()) {
                is StoreResult.Ok -> {
                    catalog = PriceCatalog(rows.value)
                    true
                }

                is StoreResult.Failed -> {
                    false
                }
            }
        }
}
