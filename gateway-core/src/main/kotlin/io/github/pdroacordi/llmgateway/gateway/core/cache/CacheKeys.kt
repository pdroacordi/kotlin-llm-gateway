package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.ContentPart
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import java.nio.ByteBuffer
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.uuid.Uuid

// Documented by their provider as not shaping the answer, and likely to vary between equal requests: a fifth name
// needs both reasons.
private val EXCLUDED = setOf("metadata", "user", "safety_identifier", "prompt_cache_key")

// Their answer depends on when they are asked.
private val UNCACHEABLE = setOf("web_search_options")

internal fun ChatRequest.isCacheable(): Boolean = extras.members.keys.none { it in UNCACHEABLE }

/**
 * Two calls share a key only if the provider would get the same request (ADR-027, CACHE-01 section 5). The key names
 * the encoding's version, so any change here raises the version in the store's key names.
 */
class CacheKeys(
    secret: ByteArray,
) {
    private val prototype: Mac

    init {
        // A secret of its own, so that no input can make this digest equal a team key's.
        val derived = mac(secret).doFinal(LABEL.encodeToByteArray())
        prototype = mac(derived)
        // A JCE provider without clone support fails here, at startup, and not on the first request.
        prototype.clone()
    }

    fun of(call: ChatCall): CacheKey {
        val out = TaggedMac(prototype.clone() as Mac)
        val encoder = KeyEncoder(out)
        out.text(OPERATION)
        out.uuid(call.team.value)
        out.text(call.deployment.provider.value)
        out.text(call.deployment.model.value)
        encoder.messages(call.request.messages)
        encoder.sorted(call.request.extras, EXCLUDED)
        return CacheKey(call.team, out.hex())
    }

    private fun mac(secret: ByteArray): Mac =
        Mac.getInstance(ALGORITHM).apply { init(SecretKeySpec(secret, ALGORITHM)) }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val LABEL = "llmgw response cache v1"
        const val OPERATION = "chat"
    }
}

private class KeyEncoder(
    private val out: TaggedMac,
) {
    fun messages(messages: List<ChatMessage>) {
        out.head(Tag.ARRAY, messages.size)
        messages.forEach { message ->
            out.text(message.role.value)
            content(message.content)
            sorted(message.extras)
        }
    }

    private fun content(content: MessageContent?) {
        when (content) {
            null -> {
                out.tag(Tag.NULL)
            }

            is MessageContent.Text -> {
                out.text(content.text)
            }

            is MessageContent.Parts -> {
                out.head(Tag.ARRAY, content.parts.size)
                content.parts.forEach(::part)
            }
        }
    }

    private fun part(part: ContentPart) {
        when (part) {
            is ContentPart.Text -> {
                out.tag(Tag.TEXT_PART)
                out.text(part.text)
                sorted(part.extras)
            }

            is ContentPart.Opaque -> {
                value(part.part)
            }
        }
    }

    /** For the levels whose member order the gateway already rewrites. */
    fun sorted(
        members: JsonValue.Object,
        excluded: Set<String> = emptySet(),
    ) {
        val kept = members.members.filterKeys { it !in excluded }
        out.head(Tag.OBJECT, kept.size)
        kept.entries.sortedBy { it.key }.forEach { member(it) }
    }

    private fun member(member: Map.Entry<String, JsonValue>) {
        out.text(member.key)
        value(member.value)
    }

    private fun value(value: JsonValue) {
        when (value) {
            JsonValue.Null -> {
                out.tag(Tag.NULL)
            }

            is JsonValue.Bool -> {
                out.tag(if (value.value) Tag.TRUE else Tag.FALSE)
            }

            is JsonValue.Number -> {
                out.tag(Tag.NUMBER)
                out.text(value.literal)
            }

            is JsonValue.Text -> {
                out.text(value.value)
            }

            is JsonValue.Array -> {
                out.head(Tag.ARRAY, value.items.size)
                value.items.forEach(::value)
            }

            // In the client's order: a schema's order is text to the model.
            is JsonValue.Object -> {
                out.head(Tag.OBJECT, value.members.size)
                value.members.entries.forEach(::member)
            }
        }
    }
}

/** Every value has a tag, and text and collections their length, so no two different calls are written alike. */
private class TaggedMac(
    private val mac: Mac,
) {
    private val buffer = ByteBuffer.allocate(BUFFER_BYTES)

    fun hex(): String {
        flush()
        return HexFormat.of().formatHex(mac.doFinal())
    }

    fun uuid(value: Uuid) {
        value.toLongs { most, least ->
            room(Long.SIZE_BYTES * 2)
            buffer.putLong(most).putLong(least)
        }
    }

    // UTF-16 code units: UTF-8 replaces an unpaired surrogate, so two different texts could become one.
    fun text(value: String) {
        head(Tag.TEXT, value.length)
        value.forEach {
            room(Char.SIZE_BYTES)
            buffer.putChar(it)
        }
    }

    fun head(
        tag: Tag,
        length: Int,
    ) {
        tag(tag)
        room(Int.SIZE_BYTES)
        buffer.putInt(length)
    }

    fun tag(tag: Tag) {
        room(1)
        buffer.put(tag.ordinal.toByte())
    }

    private fun room(bytes: Int) {
        if (buffer.remaining() < bytes) flush()
    }

    private fun flush() {
        mac.update(buffer.array(), 0, buffer.position())
        buffer.clear()
    }

    private companion object {
        const val BUFFER_BYTES = 8192
    }
}

/** The order is part of the key's version. */
private enum class Tag { NULL, FALSE, TRUE, NUMBER, TEXT, ARRAY, OBJECT, TEXT_PART }
