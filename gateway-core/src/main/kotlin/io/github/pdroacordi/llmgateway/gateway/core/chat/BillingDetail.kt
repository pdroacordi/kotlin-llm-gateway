package io.github.pdroacordi.llmgateway.gateway.core.chat

/** What a price depends on beyond [Usage]'s three counts, as the provider reported it (ADR-COST-01-004). */
data class BillingDetail(
    /** A subset of `inputTokens`, disjoint from `cachedInputTokens`. */
    val cacheWriteTokens: TokenCount = TokenCount(0),
    /** The part of [cacheWriteTokens] with the longer lifetime; null when the provider gave no split. */
    val longCacheWriteTokens: TokenCount? = null,
    /** Input and output together. */
    val audioTokens: TokenCount = TokenCount(0),
    val tier: ServiceTier = ServiceTier.STANDARD,
)
