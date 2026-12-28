package io.github.pdroacordi.llmgateway.gateway.providers.anthropic

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import tools.jackson.databind.JsonNode

/** Anthropic's `usage` so far, counts in tokens; on a stream the last value of each wins (ADR-GW-03-008). */
internal data class UsageCounts(
    val input: Long? = null,
    val output: Long? = null,
    val cacheRead: Long? = null,
    val cacheCreation: Long? = null,
    val thinking: Long? = null,
    val cacheSplit: CacheSplit? = null,
    val served: ServedTier = ServedTier(),
    val unreadable: Set<String> = emptySet(),
) {
    /** `message_start`: its `output_tokens` is a placeholder, so output comes only from `message_delta`. */
    fun startedBy(node: JsonNode?): UsageCounts =
        updatedBy(node).let { it.copy(output = null, thinking = null, unreadable = it.unreadable - OUTPUT_TOKENS) }

    /** A count absent or null in [node] keeps its value; an unreadable one omits usage until a readable one follows. */
    fun updatedBy(node: JsonNode?): UsageCounts =
        if (node == null || !node.isObject) {
            this
        } else {
            UsageCounts(
                input = node.count(INPUT_TOKENS) ?: input,
                output = node.count(OUTPUT_TOKENS) ?: output,
                cacheRead = node.count(CACHE_READ_TOKENS) ?: cacheRead,
                cacheCreation = node.count(CACHE_CREATION_TOKENS) ?: cacheCreation,
                thinking = node.get("output_tokens_details")?.count("thinking_tokens") ?: thinking,
                cacheSplit = node.get("cache_creation")?.takeUnless { it.isNull }?.let(::split) ?: cacheSplit,
                served = served.updatedBy(node),
                unreadable = unreadableAfter(node),
            )
        }

    private fun unreadableAfter(node: JsonNode): Set<String> {
        val sent = REQUIRED_READABLE.filter { node.get(it)?.isNull == false }
        return unreadable - sent.toSet() + sent.filter { node.count(it) == null }
    }

    // An unreadable half is an unreadable split, which adds up to no total.
    private fun split(node: JsonNode): CacheSplit =
        CacheSplit(node.count("ephemeral_5m_input_tokens"), node.count("ephemeral_1h_input_tokens"))

    private fun JsonNode.count(name: String): Long? =
        get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0 }?.longValue()

    private companion object {
        const val INPUT_TOKENS = "input_tokens"
        const val OUTPUT_TOKENS = "output_tokens"
        const val CACHE_READ_TOKENS = "cache_read_input_tokens"
        const val CACHE_CREATION_TOKENS = "cache_creation_input_tokens"
        val REQUIRED_READABLE = listOf(INPUT_TOKENS, OUTPUT_TOKENS, CACHE_READ_TOKENS, CACHE_CREATION_TOKENS)
    }
}

/** `cache_creation`: tokens written for 5 minutes and for 1 hour, null when unreadable. */
internal data class CacheSplit(
    val short: Long?,
    val long: Long?,
)

/** The three members that pick a price, as reported; an unreadable one is empty, which no tier can be. */
internal data class ServedTier(
    val serviceTier: String? = null,
    val speed: String? = null,
    val geography: String? = null,
) {
    fun updatedBy(node: JsonNode): ServedTier =
        ServedTier(
            serviceTier = node.reported("service_tier") ?: serviceTier,
            speed = node.reported("speed") ?: speed,
            geography = node.reported("inference_geo") ?: geography,
        )

    /** The values not at their base, joined by `+` (COST-01 section 4). */
    fun tier(): ServiceTier {
        val tier = serviceTier?.takeUnless { it == STANDARD }
        val fast = speed?.takeUnless { it == STANDARD }
        // A workspace can default to a geography that costs more, and the client never sees it.
        val placed = geography?.takeUnless { it in BASE_GEOGRAPHIES }
        val reported = listOfNotNull(tier, fast, placed)
        return when {
            reported.isEmpty() -> ServiceTier.STANDARD
            reported.any { ServiceTier.parseOrNull(it) == null } -> ServiceTier.UNRECOGNISED
            else -> ServiceTier.reported(listOfNotNull(tier, fast, placed?.let { "geo-$it" }).joinToString("+"))
        }
    }

    private fun JsonNode.reported(name: String): String? =
        get(name)?.takeUnless { it.isNull }?.let { if (it.isString) it.stringValue() else "" }

    private companion object {
        const val STANDARD = "standard"
        val BASE_GEOGRAPHIES = setOf("global", "not_available")
    }
}

/** `usage` to the gateway's meaning of it (GW-03 section 4, Usage); null counts as omitted, so it is estimated. */
internal object AnthropicUsageReader {
    fun read(node: JsonNode?): Usage? = usage(UsageCounts().updatedBy(node))

    fun usage(counts: UsageCounts): Usage? {
        val read = counts.cacheRead ?: 0
        // Null when the split's sum does not fit, so its counts cannot be real.
        val creation = if (counts.cacheCreation == null) splitTotal(counts.cacheSplit) else counts.cacheCreation
        val input = creation?.let { writes -> counts.input?.let { sum(it, read, writes) } }
        val output = counts.output
        return when {
            creation == null || input == null || output == null || counts.unreadable.isNotEmpty() -> {
                null
            }

            // The total would not fit, so the counts cannot be real.
            sum(input, output) == null -> {
                null
            }

            else -> {
                Usage(
                    TokenCount(input),
                    TokenCount(output),
                    TokenCount(read),
                    extras = extras(counts, read, creation),
                    billing = billing(counts, creation),
                )
            }
        }
    }

    // A half that is absent or unreadable makes the split unknown, so there is no total to take from it.
    private fun splitTotal(split: CacheSplit?): Long? =
        if (split?.short == null || split.long == null) 0 else sum(split.short, split.long)

    private fun billing(
        counts: UsageCounts,
        creation: Long,
    ): BillingDetail {
        val short = counts.cacheSplit?.short
        val long = counts.cacheSplit?.long
        val addsUp = short != null && long != null && sum(short, long) == creation
        return BillingDetail(
            cacheWriteTokens = TokenCount(creation),
            longCacheWriteTokens = long?.takeIf { addsUp }?.let(::TokenCount),
            tier = counts.served.tier(),
        )
    }

    // The OpenAI shape, as Usage's KDoc says, so ChatResponseWriter writes each member once.
    private fun extras(
        counts: UsageCounts,
        read: Long,
        creation: Long,
    ): JsonValue.Object =
        JsonValue.Object(
            mapOf(
                "prompt_tokens_details" to detail("cached_tokens", read),
                "completion_tokens_details" to detail("reasoning_tokens", counts.thinking ?: 0),
                "cache_creation_input_tokens" to JsonValue.Number(creation.toString()),
            ),
        )

    private fun detail(
        name: String,
        count: Long,
    ): JsonValue.Object = JsonValue.Object(mapOf(name to JsonValue.Number(count.toString())))

    private fun sum(vararg counts: Long): Long? =
        counts.fold(0L as Long?) { total, count ->
            total?.takeIf { it <= Long.MAX_VALUE - count }?.plus(count)
        }
}
