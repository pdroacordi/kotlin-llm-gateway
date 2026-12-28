package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.error.UsageLedgerUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.delay
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

/** [InMemoryUsageLedger] that takes [latency] per append, refuses [bad] events and keeps every batch it was given. */
internal class ScriptedLedger(
    var latency: Duration = Duration.ZERO,
) : UsageLedgerPort {
    val store = InMemoryUsageLedger()

    val batches = CopyOnWriteArrayList<List<UsageEvent>>()

    var bad: (UsageEvent) -> Boolean = { false }

    /** Commits and reports an outage, as an append whose answer came too late. */
    var losesAnswers = false

    override suspend fun append(events: List<UsageEvent>): StoreResult<Int> {
        batches += events.toList()
        delay(latency)
        check(events.none(bad)) { "canary-driver-message" }
        val result = store.append(events)
        return if (losesAnswers) StoreResult.Failed(UsageLedgerUnavailable) else result
    }
}
