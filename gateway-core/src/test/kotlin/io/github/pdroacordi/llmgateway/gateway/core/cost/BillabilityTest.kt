package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class BillabilityTest {
    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("rows")
    fun `each failure says whether the provider may have billed`(
        failure: ProviderFailure,
        mayHaveBilled: Boolean,
    ) {
        assertEquals(mayHaveBilled, failure.mayHaveBilled)
    }

    private companion object {
        @JvmStatic
        fun rows(): List<Arguments> =
            listOf(
                Arguments.of(ProviderFailure.UpstreamTimeout, true),
                Arguments.of(ProviderFailure.UpstreamError, true),
                Arguments.of(ProviderFailure.ModelNotFound, false),
                Arguments.of(ProviderFailure.RejectedByProvider(400, null, null), false),
                Arguments.of(ProviderFailure.UnsupportedByProvider("unsupported_value", "seed"), false),
                Arguments.of(ProviderFailure.UpstreamAuthFailed, false),
                Arguments.of(ProviderFailure.UpstreamRateLimited(null), false),
                Arguments.of(ProviderFailure.UpstreamQuotaExhausted, false),
                Arguments.of(ProviderFailure.ProviderUnavailable(null), false),
            )
    }
}
