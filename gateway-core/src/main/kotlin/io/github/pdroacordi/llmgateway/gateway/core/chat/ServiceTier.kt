package io.github.pdroacordi.llmgateway.gateway.core.chat

/** The tier a provider says it served, which can differ from the one the client asked for (COST-01 section 4). */
@JvmInline
value class ServiceTier private constructor(
    val value: String,
) {
    companion object {
        val STANDARD = ServiceTier("standard")

        /** What a provider reported in a form no price can name. */
        val UNRECOGNISED = ServiceTier("unrecognised")

        private val PATTERN = Regex("[a-z0-9][a-z0-9_.+-]{0,63}")

        fun parseOrNull(raw: String): ServiceTier? = if (PATTERN.matches(raw)) ServiceTier(raw) else null

        /** For a provider's value; absent is the caller's to read. */
        fun reported(raw: String): ServiceTier = parseOrNull(raw) ?: UNRECOGNISED
    }
}
