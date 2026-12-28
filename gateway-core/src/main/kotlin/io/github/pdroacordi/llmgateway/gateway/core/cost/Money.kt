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
    fun toUsdPerMillion(): String {
        val decimals = (picoUsd % PER_USD).toString().padStart(DECIMALS, '0').trimEnd('0')
        val whole = (picoUsd / PER_USD).toString()
        return if (decimals.isEmpty()) whole else "$whole.$decimals"
    }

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
}
