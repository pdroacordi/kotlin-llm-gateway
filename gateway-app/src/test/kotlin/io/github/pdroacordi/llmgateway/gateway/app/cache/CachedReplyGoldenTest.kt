package io.github.pdroacordi.llmgateway.gateway.app.cache

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** Replicas share entries, so a change to this text needs another version in the key's name (`RedisResponseCache`). */
class CachedReplyGoldenTest {
    private val json = CachedReplyJson(JsonMapper.builder().build())

    @Test
    fun `the entry of version v1 is this text`() {
        assertEquals(ENTRY, json.encode(CachedReplyJsonTest.FULL).decodeToString())
        assertEquals(CachedReplyJsonTest.FULL, json.decode(ENTRY.encodeToByteArray()))
    }

    private companion object {
        const val ENTRY =
            """{"stored_at":1798416000123,"deployment":"openai","provider":"openai","model":"gpt-x",""" +
                """"completion":{"id":"chatcmpl-1","created":1793750400,"model":"gpt-x-2026-01-01",""" +
                """"choices":[{"index":0,"content":"Hi \"there\"","message_extras":{"refusal":null},""" +
                """"finish_reason":"stop","extras":{"logprobs":null}}],""" +
                """"extras":{"service_tier":"default"}},""" +
                """"usage":{"input":14,"output":2,"cached":3,"extras":{"detail":1.0},""" +
                """"billing":{"cache_write":4,"long_cache_write":1,"audio":5,"tier":"priority"}}}"""
    }
}
