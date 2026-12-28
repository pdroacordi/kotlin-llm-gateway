package io.github.pdroacordi.llmgateway.gateway.providers.openai

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.providers.json.toJsonValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper

/** The argument is a completion or a chunk: the tier sits beside `usage`, not in it. */
class OpenAiUsageReaderTest {
    private val mapper = JsonMapper.builder().build()

    private fun read(json: String): Usage? = OpenAiUsageReader.read(mapper.readTree(json))

    private fun billing(
        promptDetails: String = "{}",
        completionDetails: String = "{}",
    ): BillingDetail =
        checkNotNull(
            read(
                """{"usage":{"prompt_tokens":100,"completion_tokens":40,
                "prompt_tokens_details":$promptDetails,"completion_tokens_details":$completionDetails}}""",
            ),
        ).billing

    private fun tier(member: String): String =
        checkNotNull(read("""{$member"usage":{"prompt_tokens":1,"completion_tokens":1}}""")).billing.tier.value

    @Test
    fun `usage with no detail has the default billing`() {
        assertEquals(BillingDetail(), read("""{"usage":{"prompt_tokens":1,"completion_tokens":1}}""")?.billing)
    }

    @Test
    fun `cache writes are read, and their split is unknown`() {
        val billing = billing("""{"cached_tokens":20,"cache_write_tokens":30}""")

        assertEquals(TokenCount(30), billing.cacheWriteTokens)
        assertNull(billing.longCacheWriteTokens)
    }

    @Test
    fun `audio tokens are the sum of input and output`() {
        val billing = billing("""{"audio_tokens":3}""", """{"audio_tokens":4}""")

        assertEquals(TokenCount(7), billing.audioTokens)
    }

    @Test
    fun `audio counts that overflow together stay above 0 and lose no answer`() {
        val huge = """{"audio_tokens":9223372036854775807}"""

        assertEquals(TokenCount(Long.MAX_VALUE), billing(huge, huge).audioTokens)
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "\"1\"", "-1", "1.5", "99999999999999999999"])
    fun `an unreadable write or audio count is 0, with usage intact`(value: String) {
        val details = """{"cache_write_tokens":$value,"audio_tokens":$value}"""

        assertEquals(BillingDetail(), billing(details, details))
    }

    @ParameterizedTest
    @CsvSource(
        "'', standard",
        "null, standard",
        "\"default\", standard",
        "\"standard\", standard",
        "\"priority\", priority",
        "\"flex\", flex",
        "5, unrecognised",
        "{}, unrecognised",
        "\"Not A Tier\", unrecognised",
        "\"\", unrecognised",
        quoteCharacter = '\'',
    )
    fun `the served tier is the reply's service_tier`(
        reported: String,
        expected: String,
    ) {
        assertEquals(expected, tier(if (reported.isEmpty()) "" else """"service_tier":$reported,"""))
    }

    @Test
    fun `extras keep every detail as the provider sent it`() {
        val details = """{"cached_tokens":2,"cache_write_tokens":3,"audio_tokens":0}"""
        val usage =
            read(
                """{"service_tier":"flex","usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11,
                "prompt_tokens_details":$details}}""",
            )

        assertEquals(mapOf("prompt_tokens_details" to mapper.readTree(details).toJsonValue()), usage?.extras?.members)
    }
}
