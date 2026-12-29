package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class TeamLimitsTest {
    @ParameterizedTest
    @ValueSource(ints = [1, 600, 1_000_000])
    fun `requests per minute in range`(value: Int) {
        assertEquals(value, RequestsPerMinute(value).value)
    }

    @ParameterizedTest
    @ValueSource(ints = [-1, 0, 1_000_001])
    fun `requests per minute out of range`(value: Int) {
        assertThrows(IllegalArgumentException::class.java) { RequestsPerMinute(value) }
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 100_000, 1_000_000_000])
    fun `tokens per minute in range`(value: Long) {
        assertEquals(value, TokensPerMinute(value).value)
    }

    @ParameterizedTest
    @ValueSource(longs = [-1, 0, 1_000_000_001])
    fun `tokens per minute out of range`(value: Long) {
        assertThrows(IllegalArgumentException::class.java) { TokensPerMinute(value) }
    }

    @Test
    fun `a default fills only the limit that is not set`() {
        val defaults = TeamLimits(RequestsPerMinute(10), TokensPerMinute(20))

        assertEquals(defaults, TeamLimits.NONE.orDefaults(defaults))
        assertEquals(
            TeamLimits(RequestsPerMinute(1), TokensPerMinute(20)),
            TeamLimits(RequestsPerMinute(1), null).orDefaults(defaults),
        )
        assertEquals(
            TeamLimits(RequestsPerMinute(10), TokensPerMinute(2)),
            TeamLimits(null, TokensPerMinute(2)).orDefaults(defaults),
        )
    }
}
