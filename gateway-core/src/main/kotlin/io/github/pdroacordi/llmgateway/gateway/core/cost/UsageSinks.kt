package io.github.pdroacordi.llmgateway.gateway.core.cost

/** Gives each event to every one of [sinks], in their order. */
class UsageSinks(
    private vararg val sinks: UsageSink,
) : UsageSink {
    override fun record(event: UsageEvent) {
        sinks.forEach { it.record(event) }
    }
}
