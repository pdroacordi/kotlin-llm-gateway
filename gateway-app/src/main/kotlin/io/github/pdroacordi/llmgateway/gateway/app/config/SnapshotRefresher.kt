package io.github.pdroacordi.llmgateway.gateway.app.config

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

/** What a [SnapshotRefresher] keeps fresh, and how its log lines name it. */
class Snapshot(
    /** Starts a line: `Price catalog`. */
    val name: String,
    /** What readers miss while it is not refreshed: `new prices`. */
    val missing: String,
    /** False on an outage; the last snapshot then stays. */
    val refresh: suspend () -> Boolean,
)

/**
 * Loads [snapshot] before the server accepts requests, then again every [interval]. [startupTimeout] covers every
 * attempt of the first load; past it the start goes on, without the snapshot until a refresh succeeds.
 */
open class SnapshotRefresher(
    private val snapshot: Snapshot,
    private val interval: Duration,
    private val startupTimeout: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SmartInitializingSingleton,
    DisposableBean {
    private enum class Outcome { LOADED, UNAVAILABLE, BROKEN }

    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // Only the first load, and then the loop it starts, use it.
    private var last = Outcome.LOADED

    override fun afterSingletonsInstantiated() {
        // Startup only, like TeamStoreWarmup's: a call right after the start must find the snapshot.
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
            if (snapshot.refresh()) Outcome.LOADED else Outcome.UNAVAILABLE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A bug, such as a row that cannot be mapped. The next refresh may find it gone, so the loop goes on.
            if (last != Outcome.BROKEN) log.error("{} refresh failed; the last one stays", snapshot.name, failure)
            Outcome.BROKEN
        } catch (fatal: Error) {
            // It ends the loop, and nothing else would say so.
            log.error("{} refresh stopped until a restart; the last one stays", snapshot.name, fatal)
            throw fatal
        }

    // One line per change, not one per interval.
    private fun report(outcome: Outcome) {
        if (outcome == last) return
        when (outcome) {
            Outcome.LOADED -> {
                log.info("{} refreshed again", snapshot.name)
            }

            Outcome.UNAVAILABLE -> {
                log.warn("{} not refreshed: {} can be missing until it recovers", snapshot.name, snapshot.missing)
            }

            // [refresh] has logged it, with its stack trace.
            Outcome.BROKEN -> {}
        }
        last = outcome
    }

    private companion object {
        val RETRY_PAUSE = 100.milliseconds
    }
}
