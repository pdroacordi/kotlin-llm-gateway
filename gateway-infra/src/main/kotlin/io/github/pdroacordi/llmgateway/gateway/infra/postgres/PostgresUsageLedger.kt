package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.error.UsageLedgerUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.r2dbc.spi.ConnectionFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import kotlin.time.Duration

/** `usage_ledger`, append-only (ADR-025). `timeout` covers acquire and query together, per append. */
class PostgresUsageLedger(
    connections: ConnectionFactory,
    timeout: Duration,
) : UsageLedgerPort {
    private val client = DatabaseClient.create(connections)
    private val guard = StoreGuard("Usage ledger", timeout, UsageLedgerUnavailable, log)

    override suspend fun append(events: List<UsageEvent>): StoreResult<Int> {
        if (events.isEmpty()) return StoreResult.Ok(0)
        return guard.guarded {
            val inserted =
                client
                    .sql(UsageRows.INSERT)
                    .bindValues(UsageRows.arrays(events))
                    .fetch()
                    .awaitRowsUpdated()
            StoreResult.Ok(inserted.toInt())
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PostgresUsageLedger::class.java)
    }
}
