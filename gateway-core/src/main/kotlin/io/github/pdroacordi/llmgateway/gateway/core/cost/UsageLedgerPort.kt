package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult

/** Never throws for an outage: that is a `Failed` with `UsageLedgerUnavailable`. */
interface UsageLedgerPort {
    /** Adds the events whose ID is new, all or none, and returns how many those were. */
    suspend fun append(events: List<UsageEvent>): StoreResult<Int>
}
