package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.UsageLedgerUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import java.util.concurrent.ConcurrentHashMap

/** The fake of [UsageLedgerPort]; [UsageLedgerContract] proves it equal to the real adapter (ADR-GW-04-010). */
class InMemoryUsageLedger : UsageLedgerPort {
    private val events = ConcurrentHashMap<UsageEventId, UsageEvent>()

    /** False makes every append fail as an outage does. */
    @Volatile
    var available: Boolean = true

    override suspend fun append(events: List<UsageEvent>): StoreResult<Int> =
        if (available) {
            StoreResult.Ok(events.count { this.events.putIfAbsent(it.call.id, it) == null })
        } else {
            StoreResult.Failed(UsageLedgerUnavailable)
        }

    /** In no order. */
    fun rows(): List<LedgerRow> = events.values.map { it.toLedgerRow() }

    fun rowsOf(requestId: String): List<LedgerRow> = rows().filter { it.requestId == requestId }

    fun clear() {
        events.clear()
    }
}
