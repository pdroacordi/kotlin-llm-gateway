package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.r2dbc.spi.ConnectionFactory
import kotlinx.coroutines.flow.toList
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.flow
import kotlin.time.Duration

/** `model_prices`, append-only (ADR-COST-01-006). `timeout` covers acquire and query together, per operation. */
class PostgresPriceStore(
    connections: ConnectionFactory,
    timeout: Duration,
) : PriceStorePort {
    private val client = DatabaseClient.create(connections)
    private val guard = StoreGuard("Price", timeout, PriceStoreUnavailable, log)

    override suspend fun add(price: ModelPrice): StoreResult<ModelPrice> =
        guard.guarded {
            val stored =
                client
                    .sql(INSERT)
                    .bindPrice(price)
                    .map { row, _ -> row.price() }
                    .awaitOne()
            StoreResult.Ok(stored)
        }

    override suspend fun list(page: PageRequest): StoreResult<Page<ModelPrice>> =
        guard.guarded {
            val rows =
                client
                    .sql("SELECT $COLUMNS FROM model_prices WHERE id > :after ORDER BY id LIMIT :limit")
                    .bindPage(page)
                    .map { row, _ -> row.price() }
                    .flow()
                    .toList()
            StoreResult.Ok(rows.toPage(page))
        }

    override suspend fun loadAll(): StoreResult<List<ModelPrice>> =
        guard.guarded {
            val rows =
                client
                    .sql("SELECT $COLUMNS FROM model_prices")
                    .map { row, _ -> row.price() }
                    .flow()
                    .toList()
            StoreResult.Ok(rows)
        }

    private companion object {
        const val COLUMNS =
            "id, provider, model, service_tier, above_input_tokens, effective_from, input_rate, output_rate, " +
                "cache_read_rate, cache_write_rate, cache_write_long_rate, created_at"
        const val INSERT =
            "INSERT INTO model_prices ($COLUMNS) VALUES (:id, :provider, :model, :service_tier, " +
                ":above_input_tokens, :effective_from, :input_rate, :output_rate, :cache_read_rate, " +
                ":cache_write_rate, :cache_write_long_rate, :created_at) RETURNING $COLUMNS"
        val log: Logger = LoggerFactory.getLogger(PostgresPriceStore::class.java)
    }
}
