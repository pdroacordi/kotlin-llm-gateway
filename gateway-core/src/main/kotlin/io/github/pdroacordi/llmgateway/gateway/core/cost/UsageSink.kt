package io.github.pdroacordi.llmgateway.gateway.core.cost

fun interface UsageSink {
    /** Does not suspend, block or throw: it runs on event loops and in cancelled coroutines. */
    fun record(event: UsageEvent)
}
