package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.HttpHeaders
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class RateLimitHeadersTest {
    private fun written(admission: Admission): Map<String, String> =
        HttpHeaders().also { RateLimitHeaders.write(admission, it) }.toSingleValueMap()

    @ParameterizedTest
    @CsvSource(
        "0s, 0ms",
        "17ms, 17ms",
        "16.2ms, 17ms",
        "999ms, 999ms",
        "999.1ms, 1s",
        "1s, 1s",
        "1.001s, 2s",
        "6s, 6s",
        "59.5s, 1m0s",
        "60s, 1m0s",
        "61s, 1m1s",
        "6m, 6m0s",
    )
    fun `a reset is in OpenAI's form, rounded up`(
        duration: String,
        expected: String,
    ) {
        val headers = written(Admission.Admitted(LimitState(5, 4, Duration.parse(duration)), null))

        assertEquals(expected, headers["x-ratelimit-reset-requests"])
    }

    @Test
    fun `both limits give six headers, on a refusal too`() {
        val requests = LimitState(600, 599, 1.seconds)
        val tokens = LimitState(1_000_000_000, 0, 360.seconds)
        val expected =
            mapOf(
                "x-ratelimit-limit-requests" to "600",
                "x-ratelimit-remaining-requests" to "599",
                "x-ratelimit-reset-requests" to "1s",
                "x-ratelimit-limit-tokens" to "1000000000",
                "x-ratelimit-remaining-tokens" to "0",
                "x-ratelimit-reset-tokens" to "6m0s",
            )

        assertEquals(expected, written(Admission.Admitted(requests, tokens)))
        assertEquals(expected, written(Admission.Refused(LimitKind.TOKENS, 1.seconds, requests, tokens)))
    }

    @Test
    fun `one limit gives its three headers only`() {
        val names = written(Admission.Admitted(null, LimitState(5, 5, Duration.ZERO))).keys

        assertEquals(
            setOf("x-ratelimit-limit-tokens", "x-ratelimit-remaining-tokens", "x-ratelimit-reset-tokens"),
            names,
        )
    }

    @Test
    fun `no limit and no answer give none`() {
        assertTrue(written(Admission.Unlimited).isEmpty())
        assertTrue(written(Admission.Unchecked).isEmpty())
    }
}
