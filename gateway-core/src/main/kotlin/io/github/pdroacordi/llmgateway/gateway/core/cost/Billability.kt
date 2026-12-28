package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure

/**
 * Whether the provider may have billed a call that failed with nothing received. Exhaustive, so a new failure does not
 * compile until it is classified. That a refusal is not billed is this project's reading (COST-02 claim U8).
 */
val ProviderFailure.mayHaveBilled: Boolean
    get() =
        when (this) {
            ProviderFailure.UpstreamTimeout,
            ProviderFailure.UpstreamError,
            -> true

            ProviderFailure.ModelNotFound,
            is ProviderFailure.RejectedByProvider,
            is ProviderFailure.UnsupportedByProvider,
            ProviderFailure.UpstreamAuthFailed,
            is ProviderFailure.UpstreamRateLimited,
            ProviderFailure.UpstreamQuotaExhausted,
            is ProviderFailure.ProviderUnavailable,
            -> false
        }
