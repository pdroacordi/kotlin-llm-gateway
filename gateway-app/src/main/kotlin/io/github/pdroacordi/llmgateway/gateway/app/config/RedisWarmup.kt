package io.github.pdroacordi.llmgateway.gateway.app.config

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.SmartInitializingSingleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [attempt] once before the server accepts requests, for at most [startupTimeout], and then every second until it
 * has succeeded once: Lettuce reconnects by itself only after a first connection. It never fails the start.
 */
class RedisWarmup(
    private val startupTimeout: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val attempt: suspend () -> Boolean,
) : SmartInitializingSingleton,
    DisposableBean {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    override fun afterSingletonsInstantiated() {
        // Startup only, as in SnapshotRefresher.
        val warmed = runBlocking { first() }
        if (!warmed) retry()
    }

    internal suspend fun first(): Boolean = withTimeoutOrNull(startupTimeout) { attempt() } ?: false

    internal fun retry() {
        scope.launch {
            do delay(RETRY_PAUSE) while (!attempt())
        }
    }

    override fun destroy() {
        scope.cancel()
    }

    private companion object {
        val RETRY_PAUSE = 1.seconds
    }
}
