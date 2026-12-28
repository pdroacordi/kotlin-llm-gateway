package io.github.pdroacordi.llmgateway.gateway.infra.otel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class SafeLabelTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "gpt-4o-2024-08-06", "claude-sonnet-4-5", "openai/gpt-4o", "ft:gpt-4o:acme::id", "a", "4o",
            "model@2026+x_y", "tool_calls", "chatcmpl-A1b2", "task-large", "acme/disk-1", "myllmgw_1",
        ],
    )
    fun `a label passes unchanged`(value: String) {
        assertEquals(value, SafeLabel.of(value))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", " ", "two words", "line\nbreak", "-leading", "_other", "caf\u00e9", "\"quoted\"", "a?b=c", "{json}",
            "sk-abc", "sk-proj-abc", "llmgw_abc", "openai/sk-proj-abc", "ft:sk-abc", "a-sk-abc", "a_sk-abc",
            "openai/llmgw_abc",
        ],
    )
    fun `free text and anything with a part that starts like a key become the constant`(value: String) {
        assertEquals("_other", SafeLabel.of(value))
    }

    @Test
    fun `the limit is 128 characters`() {
        assertEquals("a".repeat(128), SafeLabel.of("a".repeat(128)))
        assertEquals("_other", SafeLabel.of("a".repeat(129)))
    }
}
