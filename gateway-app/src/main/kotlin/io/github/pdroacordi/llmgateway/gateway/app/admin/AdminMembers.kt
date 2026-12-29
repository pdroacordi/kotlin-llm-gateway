package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

// What the readers and handlers of /admin/v1 share. No failure quotes a value.

// ISO_OFFSET_DATE_TIME alone also takes a time with no seconds, which RFC 3339 does not.
private val RFC_3339 = Regex("""\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}:\d{2}(\.\d+)?([Zz]|[+-]\d{2}:\d{2})""")

// Of a team's `rate_limits` and of the body that sets them.
internal const val REQUESTS_PER_MINUTE = "requests_per_minute"
internal const val TOKENS_PER_MINUTE = "tokens_per_minute"

internal const val RESPONSE_CACHE = "response_cache"

// Of a team's `response_cache` and of the body that sets it.
internal const val TTL_SECONDS = "ttl_seconds"

// A typo of an optional member would otherwise take its default in silence (ADR-GW-04-007).
internal fun ObjectNode.refuseOtherMembers(allowed: Set<String>) {
    if (!allowed.containsAll(propertyNames())) {
        throw GatewayErrorException(GatewayError.InvalidRequest.unknownMember)
    }
}

/** Null when absent or JSON null; [invalid] when it is anything but an RFC 3339 string. */
internal fun JsonNode?.instantOrNull(invalid: GatewayError): Instant? {
    if (this == null || isNull) return null
    val text = takeIf { it.isString }?.stringValue()?.takeIf { RFC_3339.matches(it) }
    return text?.let(::parsedOrNull) ?: throw GatewayErrorException(invalid)
}

private fun parsedOrNull(text: String): Instant? =
    try {
        OffsetDateTime.parse(text).toInstant()
    } catch (_: DateTimeParseException) {
        null
    }

internal fun <T> StoreResult<T>.orThrow(): T =
    when (this) {
        is StoreResult.Ok -> value
        is StoreResult.Failed -> throw GatewayErrorException(error)
    }
