package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.ChatRequests.Companion.obj
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource

class StorableReplyTest {
    private fun choice(
        reason: String? = "stop",
        content: String? = "Hello",
        extras: JsonValue.Object = JsonValue.Object.EMPTY,
    ) = ChatChoice(0, AssistantMessage(content, extras), reason?.let(::FinishReason))

    private fun reply(
        vararg choices: ChatChoice,
        usage: Usage? = USAGE,
        endKnown: Boolean = true,
    ) = ProviderResult
        .Completed(ChatCompletion("id", 1, ChatRequests.MODEL, choices.toList()), usage, endKnown)
        .unstorable()

    @Test
    fun `a whole text answer is stored`() {
        assertNull(reply(choice()))
        assertNull(reply(choice(), choice()))
    }

    @Test
    fun `tool calls are stored, with text or without`() {
        val calls = obj("tool_calls" to JsonValue.Array(listOf(obj("id" to JsonValue.Text("call_1")))))

        assertNull(reply(choice("tool_calls", content = null, extras = calls)))
        assertNull(reply(choice("tool_calls", extras = calls)))
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["length", "content_filter", "pause_turn", "function_call", "a_new_reason", ""])
    fun `any other end is not`(reason: String?) {
        assertEquals(NotStored.INCOMPLETE, reply(choice(reason)))
    }

    @Test
    fun `an end the adapter did not know is not, whatever the client is told`() {
        assertEquals(NotStored.INCOMPLETE, reply(choice(), endKnown = false))
        assertEquals(NotStored.INCOMPLETE, reply(choice("tool_calls"), endKnown = false))
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = [""])
    fun `an empty answer is not, which an audio answer also is`(content: String?) {
        assertEquals(NotStored.INCOMPLETE, reply(choice(content = content)))
        assertEquals(
            NotStored.INCOMPLETE,
            reply(choice(content = content, extras = obj("audio" to obj("id" to JsonValue.Text("audio_1"))))),
        )
    }

    @Test
    fun `one cut choice of two keeps both out, and so does no choice`() {
        assertEquals(NotStored.INCOMPLETE, reply(choice(), choice("length")))
        assertEquals(NotStored.INCOMPLETE, reply(choice("length"), choice()))
        assertEquals(NotStored.INCOMPLETE, reply())
    }

    @Test
    fun `a refusal is not stored, and a null one is no refusal`() {
        assertNull(reply(choice(extras = obj("refusal" to JsonValue.Null))))
        assertEquals(NotStored.REFUSAL, reply(choice(extras = obj("refusal" to JsonValue.Text("No.")))))
        assertEquals(NotStored.REFUSAL, reply(choice(), choice(extras = obj("refusal" to JsonValue.Text("No.")))))
    }

    @Test
    fun `usage the provider did not report is not replayed as if it had`() {
        assertEquals(NotStored.USAGE_UNKNOWN, reply(choice(), usage = null))
        assertEquals(NotStored.USAGE_UNKNOWN, reply(choice(), usage = USAGE.copy(estimated = true)))
    }

    private companion object {
        val USAGE = Usage(TokenCount(14), TokenCount(2))
    }
}
