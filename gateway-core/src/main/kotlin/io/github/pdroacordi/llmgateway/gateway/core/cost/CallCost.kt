package io.github.pdroacordi.llmgateway.gateway.core.cost

/** A call the catalog cannot price correctly is [Unpriced], never 0 (ADR-024). */
sealed interface CallCost {
    /** What a client is shown: null when no cost is known, which never means free. */
    val usd: String? get() = (this as? Priced)?.cost?.toUsd()

    data class Priced(
        val cost: Cost,
        val price: ModelPrice,
    ) : CallCost

    data class Unpriced(
        val reason: UnpricedReason,
    ) : CallCost
}

enum class UnpricedReason {
    CATALOG_NOT_LOADED,

    /** No row in effect for the provider, model, tier and input size. */
    NO_PRICE,

    /** The row has no rate for a kind of token the call used. */
    NO_RATE,

    /** Cache writes with no split, and a row whose two write rates differ. */
    CACHE_TTL_UNKNOWN,
    AUDIO_TOKENS,

    /** The provider's counts contradict each other. */
    INCONSISTENT_USAGE,
    OVERFLOW,

    /** Nobody reported what the call used. Only [CallMeter] gives it. */
    USAGE_UNKNOWN,
}
