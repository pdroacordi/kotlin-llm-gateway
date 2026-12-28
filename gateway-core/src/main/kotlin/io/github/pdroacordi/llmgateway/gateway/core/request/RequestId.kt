package io.github.pdroacordi.llmgateway.gateway.core.request

import java.time.Instant
import kotlin.uuid.Uuid

/** The gateway's ID for one request: a UUIDv7, opaque to clients (ADR-FND-04-002). */
@JvmInline
value class RequestId(
    val value: Uuid,
) {
    /** When the gateway received the request, to the millisecond: the UUIDv7's own timestamp (ADR-COST-01-008). */
    val receivedAt: Instant get() =
        Instant.ofEpochMilli(
            value.toLongs { mostSignificant, _ ->
                mostSignificant ushr
                    TIMESTAMP_SHIFT
            },
        )

    /** Canonical lowercase hex-and-dash, 36 characters. */
    override fun toString(): String = value.toString()

    private companion object {
        // The 48-bit unix_ts_ms field sits above the version and rand_a, 16 bits.
        const val TIMESTAMP_SHIFT = 16
    }
}
