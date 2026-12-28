package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.providers.openai.OpenAiServiceTier

/** The `ProviderId` of each provider the gateway has an adapter for, enabled or not. */
internal object ProviderNames {
    const val OPENAI = "openai"
    const val ANTHROPIC = "anthropic"
    val ALL = setOf(OPENAI, ANTHROPIC)

    /** Names of a provider's base tier that its adapter reports as `standard`, so a price at one is never charged. */
    val BASE_TIER_ALIASES = mapOf(OPENAI to setOf(OpenAiServiceTier.DEFAULT))
}
