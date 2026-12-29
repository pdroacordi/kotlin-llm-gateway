package io.github.pdroacordi.llmgateway.gateway.app.cache

import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheDirectives
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError.InvalidRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.HttpHeaders
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

class CacheHeadersTest {
    private fun read(vararg lines: String): CacheDirectives =
        CacheHeaders.read(HttpHeaders().apply { lines.forEach { add("Cache-Control", it) } })

    private fun ttl(vararg values: String): CacheTtl? =
        CacheHeaders.read(HttpHeaders().apply { values.forEach { add("X-Gateway-Cache-TTL", it) } }).ttl

    @Test
    fun `no header asks for nothing`() {
        assertEquals(CacheDirectives(), read())
    }

    @ParameterizedTest
    @ValueSource(strings = ["no-cache", "No-Cache", " ,\tno-cache , ", "no-cache=\"x-field\"", "max-age=0"])
    fun `no-cache and an age of 0 are not answered from the cache`(line: String) {
        assertEquals(CacheDirectives(maxAge = ZERO), read(line))
    }

    @ParameterizedTest
    @ValueSource(strings = ["no-store", "NO-STORE", "private, no-store", "x=\"a,b\", no-store", "no-store, no-store"])
    fun `no-store does not store and still reads`(line: String) {
        assertEquals(CacheDirectives(store = false), read(line))
    }

    @Test
    fun `both together are a full bypass, on one line or on two`() {
        val both = CacheDirectives(maxAge = ZERO, store = false)

        assertEquals(both, read("no-cache, no-store"))
        assertEquals(both, read("no-store", "no-cache"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["max-age=60", "MAX-AGE=60", "max-age=\"60\"", "max-age = 60", "a, max-age=060 ,b"],
    )
    fun `an age limit is read in seconds`(line: String) {
        assertEquals(CacheDirectives(maxAge = 60.seconds), read(line))
    }

    @ParameterizedTest
    @ValueSource(strings = ["max-age", "max-age=", "max-age=-1", "max-age=1.5", "max-age=a", "max-age=\u0661"])
    fun `an age limit that is no whole number is no-cache`(line: String) {
        assertEquals(CacheDirectives(maxAge = ZERO), read(line))
    }

    @Test
    fun `an age limit past a Long is no limit in practice`() {
        val directives = read("max-age=99999999999999999999")

        assertEquals(true, directives.maxAge?.let { it > (365 * 86_400).seconds })
    }

    @Test
    fun `of several limits the smallest holds`() {
        assertEquals(5.seconds, read("max-age=60, max-age=5").maxAge)
        assertEquals(ZERO, read("max-age=60", "no-cache").maxAge)
        assertEquals(ZERO, read("max-age=60, max-age=x").maxAge)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "only-if-cached", "max-stale=5", "no-cachex", "x-no-store", "", ",,,", "=no-store", "\"no-store\"",
            "x=\"no-store, no-cache", "x=\"\\\", no-store\"", "s-maxage=0",
        ],
    )
    fun `anything else is ignored, and what is quoted is no directive`(line: String) {
        assertEquals(CacheDirectives(), read(line))
    }

    @Test
    fun `a long line of quotes and escapes costs neither the stack nor much time`() {
        assertEquals(CacheDirectives(), read("x=\"" + "\\\"".repeat(100_000)))
    }

    @Test
    fun `a lifetime is one integer from 1 to a day`() {
        assertEquals(CacheTtl(1), ttl("1"))
        assertEquals(CacheTtl(86_400), ttl("86400"))
        assertEquals(CacheTtl(60), ttl(" 60 "))
        assertEquals(null, ttl())
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "+1", "1.0", "86401", "99999999999999999999", "", "1h", "60, 60", "\u0661"])
    fun `any other lifetime is refused`(value: String) {
        val refused = assertThrows<GatewayErrorException> { ttl(value) }

        assertEquals(InvalidRequest.cacheTtlHeaderInvalid, refused.error)
        assertThrows<GatewayErrorException> { ttl("60", "60") }
    }
}
