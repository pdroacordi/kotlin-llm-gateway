package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.ContentPart
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamOptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.lang.reflect.Modifier

/**
 * A member promoted from `extras` to a typed field leaves the key with no sign of it (ADR-027). Whoever adds a field
 * adds it to `CacheKeys` or decides that it does not shape an answer, and then lists it here.
 */
class CacheKeyCoverageTest {
    private val fields: Map<Class<*>, Set<String>> =
        mapOf(
            // Not in the key: requestId.
            ChatCall::class.java to setOf("requestId", "team", "deployment", "request"),
            // Not in the key: id.
            Deployment::class.java to setOf("id", "provider", "model"),
            // Not in the key: model, which the deployment's replaces, and streamOptions.
            ChatRequest::class.java to setOf("model", "messages", "extras", "streamOptions"),
            // Not in the key at all.
            StreamOptions::class.java to setOf("includeUsage", "extras"),
            ChatMessage::class.java to setOf("role", "content", "extras"),
            MessageContent.Text::class.java to setOf("text"),
            MessageContent.Parts::class.java to setOf("parts"),
            ContentPart.Text::class.java to setOf("text", "extras"),
            ContentPart.Opaque::class.java to setOf("part"),
        )

    @TestFactory
    fun `every declared field is one the encoder was written for`(): List<DynamicTest> =
        fields.map { (type, known) ->
            dynamicTest(type.name.substringAfterLast('.')) {
                val declared =
                    type.declaredFields.filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }.map { it.name }

                assertEquals(known, declared.toSet())
            }
        }
}
