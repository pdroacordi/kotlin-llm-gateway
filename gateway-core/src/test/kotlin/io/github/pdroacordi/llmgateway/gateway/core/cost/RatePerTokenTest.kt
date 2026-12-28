package io.github.pdroacordi.llmgateway.gateway.core.cost

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class RatePerTokenTest {
    @ParameterizedTest
    @CsvSource(
        "3, 3000000, 3",
        "0.0625, 62500, 0.0625",
        "0, 0, 0",
        "0.000001, 1, 0.000001",
        "999999.999999, 999999999999, 999999.999999",
        "0.30, 300000, 0.3",
        "10.00, 10000000, 10",
        "100, 100000000, 100",
    )
    fun `a decimal is exact in pico-USD, and comes back in its shortest form`(
        text: String,
        picoUsd: Long,
        shortest: String,
    ) {
        val rate = checkNotNull(RatePerToken.parseOrNull(text))

        assertEquals(picoUsd, rate.picoUsd)
        assertEquals(shortest, rate.toUsdPerMillion())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "1e2", "-1", "+1", ".5", "1.", "01", "00", " 1", "1 ", "1\n", "1,5", "0x1", "NaN", "0.1234567",
            "1000000", "٣", "１",
        ],
    )
    fun `anything else is refused`(text: String) {
        assertNull(RatePerToken.parseOrNull(text))
    }

    @Test
    fun `a very long string is refused`() {
        assertNull(RatePerToken.parseOrNull("9".repeat(10_000)))
        assertNull(RatePerToken.parseOrNull("0." + "1".repeat(10_000)))
    }

    @Test
    fun `a negative rate or cost is a bug`() {
        assertThrows<IllegalArgumentException> { RatePerToken(-1) }
        assertThrows<IllegalArgumentException> { Cost(-1) }
    }
}
