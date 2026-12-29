package io.github.pdroacordi.llmgateway.gateway.app.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReplyCodec
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.providers.json.exactTreeReader
import io.github.pdroacordi.llmgateway.gateway.providers.json.readTreeOrNull
import io.github.pdroacordi.llmgateway.gateway.providers.json.toJsonNode
import io.github.pdroacordi.llmgateway.gateway.providers.json.toJsonValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * An entry as UTF-8 JSON (CACHE-01 section 5): the domain types whole, so that CACHE-04 can stream one. Any change to
 * the form needs another version in `RedisResponseCache`'s key names.
 */
class CachedReplyJson(
    private val mapper: JsonMapper,
    private val time: TimeSource = TimeSource.Monotonic,
) : CachedReplyCodec {
    private val trees = mapper.exactTreeReader()
    private val nodes = mapper.nodeFactory
    private val unreadable = AtomicLong()
    private val lastLine = AtomicReference<TimeMark?>()

    override fun encode(reply: CachedReply): ByteArray {
        val entry = nodes.objectNode()
        entry.put(STORED_AT, reply.storedAt.toEpochMilli())
        entry.put(DEPLOYMENT, reply.deployment.id.value)
        entry.put(PROVIDER, reply.deployment.provider.value)
        entry.put(MODEL, reply.deployment.model.value)
        write(entry.putObject(COMPLETION), reply.completion)
        write(entry.putObject(USAGE), reply.usage)
        return mapper.writeValueAsBytes(entry)
    }

    private fun write(
        node: ObjectNode,
        completion: ChatCompletion,
    ) {
        node.put(ID, completion.id)
        node.put(CREATED, completion.created)
        node.put(MODEL, completion.model.value)
        val choices = node.putArray(CHOICES)
        completion.choices.forEach { choice ->
            choices
                .addObject()
                .put(INDEX, choice.index)
                .put(CONTENT, choice.message.content)
                .put(MESSAGE_EXTRAS, choice.message.extras)
                .put(FINISH_REASON, choice.finishReason?.value)
                .put(EXTRAS, choice.extras)
        }
        node.put(EXTRAS, completion.extras)
    }

    private fun write(
        node: ObjectNode,
        usage: Usage,
    ) {
        node.put(INPUT, usage.inputTokens.value)
        node.put(OUTPUT, usage.outputTokens.value)
        node.put(CACHED, usage.cachedInputTokens?.value)
        node.put(EXTRAS, usage.extras)
        node
            .putObject(BILLING)
            .put(CACHE_WRITE, usage.billing.cacheWriteTokens.value)
            .put(LONG_CACHE_WRITE, usage.billing.longCacheWriteTokens?.value)
            .put(AUDIO, usage.billing.audioTokens.value)
            .put(TIER, usage.billing.tier.value)
    }

    private fun ObjectNode.put(
        name: String,
        value: JsonValue.Object,
    ): ObjectNode = apply { set(name, value.toJsonNode(nodes)) }

    override fun decode(bytes: ByteArray): CachedReply? {
        val reply =
            try {
                trees.readTreeOrNull(bytes)?.let { reply(Members(it)) }
            } catch (_: Unreadable) {
                null
            }
        if (reply == null) reportUnreadable()
        return reply
    }

    private fun Members.model(): ModelName = ModelName(text(MODEL).ifBlank { throw Unreadable() })

    private fun reply(entry: Members): CachedReply =
        CachedReply(
            Deployment(DeploymentId(entry.text(DEPLOYMENT)), ProviderId(entry.text(PROVIDER)), entry.model()),
            completion(Members(entry.of(COMPLETION))),
            usage(Members(entry.of(USAGE))),
            Instant.ofEpochMilli(entry.long(STORED_AT)),
        )

    private fun completion(node: Members): ChatCompletion =
        ChatCompletion(
            node.text(ID),
            node.long(CREATED),
            node.model(),
            node.items(CHOICES).map { choice(Members(it)) },
            node.extras(EXTRAS),
        )

    private fun choice(node: Members): ChatChoice =
        ChatChoice(
            node.int(INDEX),
            AssistantMessage(node.textOrNull(CONTENT), node.extras(MESSAGE_EXTRAS)),
            node.textOrNull(FINISH_REASON)?.let(::FinishReason),
            node.extras(EXTRAS),
        )

    private fun usage(node: Members): Usage {
        val billing = Members(node.of(BILLING))
        return Usage(
            node.tokens(INPUT),
            node.tokens(OUTPUT),
            node.tokensOrNull(CACHED),
            extras = node.extras(EXTRAS),
            billing =
                BillingDetail(
                    billing.tokens(CACHE_WRITE),
                    billing.tokensOrNull(LONG_CACHE_WRITE),
                    billing.tokens(AUDIO),
                    ServiceTier.parseOrNull(billing.text(TIER)) ?: throw Unreadable(),
                ),
        )
    }

    // The entry's bytes hold a reply, so only their number is told.
    private fun reportUnreadable() {
        unreadable.incrementAndGet()
        val last = lastLine.get()
        val due = last == null || last.elapsedNow() >= LINE_INTERVAL
        if (due && lastLine.compareAndSet(last, time.markNow())) {
            log.warn("Unreadable cache entries: count={}", unreadable.getAndSet(0))
        }
    }

    private class Unreadable : RuntimeException(null, null, false, false)

    /** An object whose members must all be there and of their type: a missing one is not null. */
    private class Members(
        private val node: JsonNode,
    ) {
        fun of(name: String): JsonNode = node.get(name) ?: throw Unreadable()

        private fun nullable(name: String): JsonNode? = of(name).takeUnless { it.isNull }

        fun textOrNull(name: String): String? =
            nullable(name)?.let { if (it.isString) it.stringValue() else throw Unreadable() }

        fun text(name: String): String = textOrNull(name) ?: throw Unreadable()

        private fun longOrNull(name: String): Long? =
            nullable(name)?.let {
                if (it.isIntegralNumber &&
                    it.canConvertToLong()
                ) {
                    it.longValue()
                } else {
                    throw Unreadable()
                }
            }

        fun long(name: String): Long = longOrNull(name) ?: throw Unreadable()

        fun int(name: String): Int =
            of(name).let { if (it.canConvertToInt()) long(name).toInt() else throw Unreadable() }

        fun tokensOrNull(name: String): TokenCount? =
            longOrNull(name)?.let { if (it >= 0) TokenCount(it) else throw Unreadable() }

        fun tokens(name: String): TokenCount = tokensOrNull(name) ?: throw Unreadable()

        fun items(name: String): Collection<JsonNode> =
            of(name).let { if (it.isArray) it.values() else throw Unreadable() }

        fun extras(name: String): JsonValue.Object = of(name).toJsonValue() as? JsonValue.Object ?: throw Unreadable()
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(CachedReplyJson::class.java)
        val LINE_INTERVAL = 1.minutes

        const val STORED_AT = "stored_at"
        const val DEPLOYMENT = "deployment"
        const val PROVIDER = "provider"
        const val MODEL = "model"
        const val COMPLETION = "completion"
        const val ID = "id"
        const val CREATED = "created"
        const val CHOICES = "choices"
        const val INDEX = "index"
        const val CONTENT = "content"
        const val MESSAGE_EXTRAS = "message_extras"
        const val FINISH_REASON = "finish_reason"
        const val EXTRAS = "extras"
        const val USAGE = "usage"
        const val INPUT = "input"
        const val OUTPUT = "output"
        const val CACHED = "cached"
        const val BILLING = "billing"
        const val CACHE_WRITE = "cache_write"
        const val LONG_CACHE_WRITE = "long_cache_write"
        const val AUDIO = "audio"
        const val TIER = "tier"
    }
}
