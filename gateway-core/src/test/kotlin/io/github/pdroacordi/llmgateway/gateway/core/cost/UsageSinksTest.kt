package io.github.pdroacordi.llmgateway.gateway.core.cost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UsageSinksTest {
    @Test
    fun `every sink gets every event, in the order of the sinks`() {
        val seen = mutableListOf<Pair<String, UsageEvent>>()
        val sinks = UsageSinks({ seen += "first" to it }, { seen += "second" to it })
        val events = listOf(TestEvents.priced(1), TestEvents.unknown(2))

        events.forEach(sinks::record)

        assertEquals(events.flatMap { listOf("first" to it, "second" to it) }, seen)
    }
}
