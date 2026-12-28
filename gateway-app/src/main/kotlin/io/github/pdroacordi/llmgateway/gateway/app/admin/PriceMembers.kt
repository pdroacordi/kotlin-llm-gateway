package io.github.pdroacordi.llmgateway.gateway.app.admin

/** The member names of COST-01 section 4, one spelling for the reader and the writer. */
internal object PriceMembers {
    const val PROVIDER = "provider"
    const val MODEL = "model"
    const val SERVICE_TIER = "service_tier"
    const val ABOVE_INPUT_TOKENS = "above_input_tokens"
    const val EFFECTIVE_FROM = "effective_from"
    const val RATES = "usd_per_million_tokens"
    const val INPUT = "input"
    const val OUTPUT = "output"
    const val CACHE_READ = "cache_read"
    const val CACHE_WRITE = "cache_write"
    const val CACHE_WRITE_LONG = "cache_write_long"
}
