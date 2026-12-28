package io.github.pdroacordi.llmgateway.gateway.core.cost

/** pico-USD per token, which equals micro-USD per million tokens (ADR-024). */
@JvmInline
value class RatePerToken(
    val picoUsd: Long,
) {
    init {
        require(picoUsd >= 0) { "A rate cannot be negative." }
    }

    /** Shortest decimal, USD per million tokens. */
    fun toUsdPerMillion(): String = shortestDecimal(picoUsd, PER_USD, DECIMALS)

    companion object {
        /** Null for anything but a plain decimal below 1 000 000 with at most six decimals. */
        fun parseOrNull(usdPerMillion: String): RatePerToken? =
            USD_PER_MILLION.matchEntire(usdPerMillion)?.destructured?.let { (whole, decimals) ->
                RatePerToken(whole.toLong() * PER_USD + decimals.padEnd(DECIMALS, '0').toLong())
            }

        private const val DECIMALS = 6

        // pico-USD per token in one USD per million tokens.
        private const val PER_USD = 1_000_000L

        // Bounds the digits before the parse, so no number of a client's choosing is ever built.
        private val USD_PER_MILLION = Regex("""(0|[1-9][0-9]{0,5})(?:\.([0-9]{1,6}))?""")
    }
}

/** pico-USD, exact: nothing rounds before display (ADR-024). */
@JvmInline
value class Cost(
    val picoUsd: Long,
) {
    init {
        require(picoUsd >= 0) { "A cost cannot be negative." }
    }

    /** Shortest exact decimal, USD. */
    fun toUsd(): String = shortestDecimal(picoUsd, PER_USD, DECIMALS)

    private companion object {
        const val DECIMALS = 12
        const val PER_USD = 1_000_000_000_000L
    }
}

/** [units] over [perWhole], which is 10 to the power of [decimals]. */
private fun shortestDecimal(
    units: Long,
    perWhole: Long,
    decimals: Int,
): String {
    val fraction = (units % perWhole).toString().padStart(decimals, '0').trimEnd('0')
    val whole = (units / perWhole).toString()
    return if (fraction.isEmpty()) whole else "$whole.$fraction"
}
