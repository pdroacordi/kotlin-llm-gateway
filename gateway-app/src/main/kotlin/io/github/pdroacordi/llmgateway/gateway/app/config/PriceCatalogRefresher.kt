package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.SmartInitializingSingleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Loads the price catalog before the server accepts requests, then again every [interval]. [startupTimeout] covers
 * every attempt of the first load; past it the start goes on, and calls are unpriced until a refresh succeeds.
 */
class PriceCatalogRefresher(
    private val book: PriceBook,
    private val interval: Duration,
    private val startupTimeout: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SmartInitializingSingleton,
    DisposableBean {
    private enum class Outcome { LOADED, UNAVAILABLE, BROKEN }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // Only the first load, and then the loop it starts, use it.
    private var last = Outcome.LOADED

    override fun afterSingletonsInstantiated() {
        // Startup only, like TeamStoreWarmup's: a call right after the start must have its price.
        runBlocking { loadFirst() }
        start()
    }

    internal suspend fun loadFirst() {
        val loaded =
            withTimeoutOrNull(startupTimeout) {
                // A cold connect outlasts max-acquire-time, so an outage is reported only at the deadline.
                while (true) {
                    val outcome = refresh()
                    if (outcome != Outcome.UNAVAILABLE) report(outcome)
                    if (outcome == Outcome.LOADED) break
                    delay(RETRY_PAUSE)
                }
            }
        if (loaded == null && last == Outcome.LOADED) report(Outcome.UNAVAILABLE)
    }

    internal fun start() {
        scope.launch {
            while (true) {
                delay(interval)
                report(refresh())
            }
        }
    }

    override fun destroy() {
        scope.cancel()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun refresh(): Outcome =
        try {
            if (book.refresh()) Outcome.LOADED else Outcome.UNAVAILABLE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A bug, such as a row that cannot be mapped. The next refresh may find it gone, so the loop goes on.
            if (last != Outcome.BROKEN) log.error("Price catalog refresh failed; the last catalog stays", failure)
            Outcome.BROKEN
        } catch (fatal: Error) {
            // It ends the loop, and nothing else would say so.
            log.error("Price catalog refresh stopped until a restart; the last catalog stays", fatal)
            throw fatal
        }

    // One line per change, not one per interval.
    private fun report(outcome: Outcome) {
        if (outcome == last) return
        when (outcome) {
            Outcome.LOADED -> log.info("Price catalog refreshed again")
            Outcome.UNAVAILABLE -> log.warn("Price catalog not refreshed: new prices can be missing until it recovers")
            Outcome.BROKEN -> Unit
        }
        last = outcome
    }

    private companion object {
        val RETRY_PAUSE = 100.milliseconds
        val log: Logger = LoggerFactory.getLogger(PriceCatalogRefresher::class.java)
    }
}
