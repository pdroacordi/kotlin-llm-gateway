package io.github.pdroacordi.llmgateway.gateway.app.cache

import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.app.request.GatewayHeaders
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheDirectives
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError.InvalidRequest
import org.springframework.http.HttpHeaders
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

/** The request headers of the cache: `cache-control` as RFC 9111 defines its request directives, and our lifetime. */
object CacheHeaders {
    private const val QUOTE = '"'
    private const val ESCAPE = '\\'

    /** Throws the 400 of a bad lifetime; nothing in `cache-control` is an error. */
    fun read(headers: HttpHeaders): CacheDirectives {
        var maxAge: Duration? = null
        var store = true
        headers.getOrEmpty(HttpHeaders.CACHE_CONTROL).flatMap(::directives).forEach { directive ->
            val name = directive.substringBefore('=').trim(::isSpace).lowercase()
            when (name) {
                "no-store" -> store = false
                "no-cache" -> maxAge = ZERO
                "max-age" -> maxAge = minOf(maxAge ?: Duration.INFINITE, age(directive.substringAfter('=', "")))
            }
        }
        return CacheDirectives(maxAge, store, ttl(headers.getOrEmpty(GatewayHeaders.CACHE_TTL)))
    }

    /** At the commas that no quoted string holds. */
    private fun directives(line: String): List<String> {
        val found = mutableListOf<String>()
        var start = 0
        var quoted = false
        var index = 0
        while (index < line.length) {
            when (line[index]) {
                QUOTE -> {
                    quoted = !quoted
                }

                ESCAPE -> {
                    if (quoted) index += 1
                }

                ',' -> {
                    if (!quoted) {
                        found += line.substring(start, index)
                        start = index + 1
                    }
                }
            }
            index += 1
        }
        return found + line.substring(start)
    }

    // RFC 9111: what is not valid freshness information is stale. A number past a Long is an age no entry has.
    private fun age(value: String): Duration {
        val text = value.trim(::isSpace).removeSurrounding("$QUOTE")
        return if (text.isDigits()) (text.toLongOrNull() ?: Long.MAX_VALUE).seconds else ZERO
    }

    private fun ttl(values: List<String>): CacheTtl? {
        if (values.isEmpty()) return null
        val text = values.singleOrNull()?.trim(::isSpace)?.takeIf { it.isDigits() }
        return text?.toLongOrNull()?.let(CacheTtl::ofOrNull)
            ?: throw GatewayErrorException(InvalidRequest.cacheTtlHeaderInvalid)
    }

    private fun isSpace(character: Char): Boolean = character == ' ' || character == '\t'

    private fun String.isDigits(): Boolean = isNotEmpty() && all { it in '0'..'9' }
}
