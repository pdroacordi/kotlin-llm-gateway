package io.github.pdroacordi.llmgateway.gateway.core.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ServiceTierTest {
    @ParameterizedTest
    @ValueSource(strings = ["standard", "priority", "flex", "fast+geo-us", "0", "a_b.c-d", "unrecognised"])
    fun `a tier inside the pattern keeps its value`(raw: String) {
        assertEquals(raw, ServiceTier.parseOrNull(raw)?.value)
        assertEquals(raw, ServiceTier.reported(raw).value)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "Priority", "+fast", "-a", "a b", "a\n", "é", "a?"])
    fun `anything outside the pattern is no tier, and unrecognised when a provider reports it`(raw: String) {
        assertNull(ServiceTier.parseOrNull(raw))
        assertEquals(ServiceTier.UNRECOGNISED, ServiceTier.reported(raw))
    }

    @Test
    fun `64 characters are accepted and 65 are not`() {
        assertEquals("a".repeat(64), ServiceTier.parseOrNull("a".repeat(64))?.value)
        assertNull(ServiceTier.parseOrNull("a".repeat(65)))
    }

    @Test
    fun `the default billing detail is plain standard input`() {
        assertEquals("standard", BillingDetail().tier.value)
        assertEquals("unrecognised", ServiceTier.UNRECOGNISED.value)
    }
}
