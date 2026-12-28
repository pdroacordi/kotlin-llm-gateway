package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.R2dbcTransientException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.slf4j.Logger
import org.springframework.dao.DataAccessException
import org.springframework.dao.NonTransientDataAccessResourceException
import org.springframework.dao.TransientDataAccessException
import org.springframework.r2dbc.UncategorizedR2dbcException
import reactor.core.publisher.Mono
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/**
 * Runs one store operation under [timeout], which covers acquire and query together. Only an outage, or
 * a rollback Postgres asks to try again, becomes [unavailable]: grammar and mapping errors are bugs, and stay
 * exceptions (GW-04 section 5).
 */
internal class StoreGuard(
    private val store: String,
    private val timeout: Duration,
    private val unavailable: GatewayError,
    private val log: Logger,
) {
    suspend fun <T> guarded(operation: suspend () -> StoreResult<T>): StoreResult<T> =
        try {
            // Mono.timeout, not withTimeoutOrNull: under Unconfined that resumes on DefaultExecutor, which BlockHound
            // does not watch (docs/knowledge/bugs/team-store-timeout-resumes-on-default-executor.md).
            mono(currentCoroutineContext().minusKey(Job)) { operation() }
                .timeout(timeout.toJavaDuration(), Mono.empty())
                .awaitSingleOrNull()
                ?: failed(TIMED_OUT, null)
        } catch (failure: TransientDataAccessException) {
            failed(failure.causeName, failure.sqlState)
        } catch (failure: NonTransientDataAccessResourceException) {
            failed(failure.causeName, failure.sqlState)
        } catch (failure: UncategorizedR2dbcException) {
            // Spring has no type for the driver's plain transient exception, which a deadlock is
            // (docs/knowledge/bugs/postgres-deadlock-drops-a-lone-usage-event.md).
            if (failure.driverFailure !is R2dbcTransientException) throw failure
            failed(failure.causeName, failure.sqlState)
        }

    // The driver's message can quote the statement or the host, so the class and SQLSTATE stand in for it.
    private fun failed(
        cause: String,
        sqlState: String?,
    ): StoreResult.Failed {
        log.warn("{} store unavailable: cause={} sqlState={}", store, cause, sqlState)
        return StoreResult.Failed(unavailable)
    }

    private companion object {
        const val TIMED_OUT = "deadline"
    }
}

// Spring nests its translation, and a cycle in a cause chain is possible.
private const val MAX_CAUSE_DEPTH = 8

private val DataAccessException.driverFailure: R2dbcException?
    get() =
        generateSequence<Throwable>(this) {
            it.cause
        }.take(MAX_CAUSE_DEPTH).filterIsInstance<R2dbcException>().firstOrNull()

private val DataAccessException.causeName: String get() = (driverFailure ?: this)::class.simpleName.orEmpty()

internal val DataAccessException.sqlState: String? get() = driverFailure?.sqlState
