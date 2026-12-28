package io.github.pdroacordi.llmgateway.gateway.core.request

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random

class RequestIdTest {
    private fun idAt(instant: Instant): RequestId =
        RequestIdGenerator(Clock.fixed(instant, ZoneOffset.UTC), Random(1)).next()

    @Test
    fun `receivedAt is the generator's clock reading to the millisecond`() {
        val received = idAt(Instant.parse("2026-12-28T12:00:00.123999Z")).receivedAt

        assertEquals(Instant.parse("2026-12-28T12:00:00.123Z"), received)
    }

    @Test
    fun `receivedAt reads the largest timestamp as a positive one`() {
        val last = Instant.ofEpochMilli((1L shl 48) - 1)

        assertEquals(last, idAt(last).receivedAt)
    }
}
