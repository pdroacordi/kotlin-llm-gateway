package io.github.pdroacordi.llmgateway.gateway.core.cost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class CostTest {
    @ParameterizedTest
    @CsvSource(
        "891000000, 0.000891",
        "1, 0.000000000001",
        "0, 0",
        "1000000000000, 1",
        "25000000000000, 25",
        "1500000000000, 1.5",
        "9223372036854775807, 9223372.036854775807",
    )
    fun `a cost is written as the shortest exact decimal in USD`(
        picoUsd: Long,
        usd: String,
    ) {
        assertEquals(usd, Cost(picoUsd).toUsd())
    }

    @Test
    fun `a cost cannot be negative`() {
        assertThrows<IllegalArgumentException> { Cost(-1) }
    }
}
