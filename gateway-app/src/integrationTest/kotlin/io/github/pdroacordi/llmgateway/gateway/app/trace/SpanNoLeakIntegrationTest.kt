package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.chat.MockBackedTest
import io.github.pdroacordi.llmgateway.gateway.app.chat.RawStream
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/** The scenarios of `StreamNoLeakIntegrationTest`, searched in the bytes the gateway exports. */
class SpanNoLeakIntegrationTest : MockBackedTest() {
    private val prompted =
        """{"model":"mock-chat","messages":[{"role":"user","content":"$PROMPT"}],"stream":true,""" +
            """"stream_options":{"include_usage":true}}"""

    private fun assertNoCanary(stream: RawStream) {
        val entry = journal().single()
        assertEquals(fingerprint(KEY), entry.at("/credential/fingerprint").stringValue())
        assertTrue(PROMPT in entry.at("/body").stringValue())

        // The export runs every second, past what `eventually` waits for.
        RECEIVER.awaitText(stream.requestId)
        val export = RECEIVER.text()
        listOf(PROVIDER_MESSAGE, ORGANIZATION, PROMPT, COMPLETION, KEY, TestKeys.TEAM_KEY).forEach { canary ->
            assertFalse(canary in export) { "$canary in the export: $export" }
        }
    }

    @Test
    fun `a success keeps the prompt, the key and the completion out of the export`() {
        scenario("""{"otherwise":{"content":{"mode":"fixed","text":"$COMPLETION"}}}""")

        val stream = rawStream(prompted)

        assertTrue(COMPLETION in stream.body) { stream.body }
        assertNoCanary(stream)
    }

    @Test
    fun `an in-band error with canaries leaves nothing in the export`() {
        scenario(
            """{"otherwise":{"error":{"status":500,"message":"$PROVIDER_MESSAGE $ORGANIZATION"},
               "fault":{"kind":"stream_error","afterPieces":1}}}""",
        )

        assertNoCanary(rawStream(prompted))
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 404, 429, 500, 503])
    fun `a provider error before the first frame with canaries leaves nothing either`(status: Int) {
        scenario("""{"otherwise":{"error":{"status":$status,"message":"$PROVIDER_MESSAGE $ORGANIZATION"}}}""")

        assertNoCanary(rawStream(prompted))
    }

    @Test
    fun `a malformed event stays out of the export`() {
        scenario(
            """{"otherwise":{"content":{"mode":"fixed","text":"$COMPLETION one"},
               "fault":{"kind":"malformed","afterPieces":1}}}""",
        )

        assertNoCanary(rawStream(prompted))
    }

    private companion object {
        const val PROVIDER_MESSAGE = "canary-provider-message"
        const val ORGANIZATION = "org-canary"
        const val PROMPT = "canary-prompt"
        const val COMPLETION = "canarycompletion"
        val RECEIVER = OtlpReceiver()

        @JvmStatic
        @DynamicPropertySource
        fun tracing(registry: DynamicPropertyRegistry) = registry.add("llmgw.tracing.otlp-endpoint", RECEIVER::endpoint)

        @JvmStatic
        @AfterAll
        fun stop() = RECEIVER.close()
    }
}
