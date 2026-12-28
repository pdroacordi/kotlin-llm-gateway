package io.github.pdroacordi.llmgateway.gateway.core.cost

import java.util.concurrent.CopyOnWriteArrayList

/** Keeps every event, so a test sees one that was recorded twice or never. */
class RecordingUsageSink : UsageSink {
    val events = CopyOnWriteArrayList<UsageEvent>()

    override fun record(event: UsageEvent) {
        events += event
    }

    fun only(): UsageEvent = events.single()
}
