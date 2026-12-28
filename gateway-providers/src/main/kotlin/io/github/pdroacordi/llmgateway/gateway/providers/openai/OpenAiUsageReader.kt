package io.github.pdroacordi.llmgateway.gateway.providers.openai

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.providers.json.extrasExcept
import tools.jackson.databind.JsonNode

/** The usage of a completion or a chunk; null when absent or unreadable, which counts as omitted. */
internal object OpenAiUsageReader {
    private const val PROMPT_DETAILS = "prompt_tokens_details"
    private const val AUDIO_TOKENS = "audio_tokens"
    private val USAGE_MEMBERS = setOf("prompt_tokens", "completion_tokens", "total_tokens")

    /** [tier] is the one that served the reply: a stream can report it on an earlier chunk only. */
    fun read(
        reply: JsonNode,
        tier: ServiceTier? = tier(reply),
    ): Usage? {
        val node = reply.get("usage")
        val input = node?.get("prompt_tokens")?.toTokenCount()
        val output = node?.get("completion_tokens")?.toTokenCount()
        val cached = node?.get(PROMPT_DETAILS)?.get("cached_tokens")?.toTokenCount()
        return when {
            node == null || input == null || output == null -> {
                null
            }

            // The total would not fit, so the counts cannot be real: a bad count, like the rows above.
            input.value > Long.MAX_VALUE - output.value -> {
                null
            }

            else -> {
                val billing = billing(node, tier ?: ServiceTier.STANDARD)
                Usage(input, output, cached, extras = node.extrasExcept(USAGE_MEMBERS), billing = billing)
            }
        }
    }

    // This API reports only the total of cache writes, so their split stays unknown.
    private fun billing(
        usage: JsonNode,
        tier: ServiceTier,
    ): BillingDetail =
        BillingDetail(
            cacheWriteTokens = TokenCount(usage.detail(PROMPT_DETAILS, "cache_write_tokens")),
            audioTokens = audio(usage),
            tier = tier,
        )

    // Capped, not added exactly: an overflow would lose a paid answer, and any count above 0 is unpriced.
    private fun audio(usage: JsonNode): TokenCount {
        val input = usage.detail(PROMPT_DETAILS, AUDIO_TOKENS)
        val output = usage.detail("completion_tokens_details", AUDIO_TOKENS)
        return TokenCount(if (input > Long.MAX_VALUE - output) Long.MAX_VALUE else input + output)
    }

    private fun JsonNode.detail(
        details: String,
        name: String,
    ): Long = get(details)?.get(name)?.toTokenCount()?.value ?: 0

    /** Null when [reply] reports none. */
    fun tier(reply: JsonNode): ServiceTier? {
        val node = reply.get("service_tier")
        return when {
            node == null || node.isNull -> null
            !node.isString -> ServiceTier.UNRECOGNISED
            node.stringValue() == OpenAiServiceTier.DEFAULT -> ServiceTier.STANDARD
            else -> ServiceTier.reported(node.stringValue())
        }
    }
}

internal fun JsonNode.toTokenCount(): TokenCount? =
    if (isIntegralNumber && canConvertToLong() && longValue() >= 0) TokenCount(longValue()) else null
