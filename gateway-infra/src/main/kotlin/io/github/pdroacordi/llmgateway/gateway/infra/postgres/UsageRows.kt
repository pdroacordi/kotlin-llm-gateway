package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallOperation
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallOutcome
import io.github.pdroacordi.llmgateway.gateway.core.cost.UnpricedReason
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import java.time.Instant
import java.util.UUID
import kotlin.uuid.toJavaUuid

/** Between [UsageEvent] and the rows of V3__usage_ledger.sql: one array per column, one element per event. */
internal object UsageRows {
    private class Column(
        val name: String,
        val type: String,
        val values: (List<UsageEvent>) -> Array<*>,
    )

    // The array must have the column's own element type: the driver picks its codec by it.
    private inline fun <reified T> column(
        name: String,
        type: String,
        crossinline value: (UsageEvent) -> T?,
    ): Column = Column(name, type) { events -> Array(events.size) { value(events[it]) } }

    private val COLUMNS =
        listOf(
            column<UUID>("request_id", "uuid") {
                it.call.id.request.value
                    .toJavaUuid()
            },
            column<Short>("call_index", "smallint") {
                it.call.id.call.value
                    .toShort()
            },
            column<UUID>("team_id", "uuid") {
                it.call.team.value
                    .toJavaUuid()
            },
            column<String>("operation", "text") { it.call.operation.stored() },
            column<String>("outcome", "text") { it.outcome.stored() },
            column<String>("deployment", "text") { it.call.deployment.id.value },
            column<String>("provider", "text") { it.call.deployment.provider.value },
            column<String>("model", "text") { it.call.deployment.model.value },
            column<String>("response_model", "text") { it.responseModel?.value },
            column<String>("service_tier", "text") {
                it.usage
                    ?.billing
                    ?.tier
                    ?.value
            },
            column<Boolean>("usage_estimated", "boolean") { it.usage?.estimated },
            column<Long>("input_tokens", "bigint") { it.usage?.inputTokens?.value },
            column<Long>("output_tokens", "bigint") { it.usage?.outputTokens?.value },
            column<Long>("cached_input_tokens", "bigint") { it.usage?.cachedInputTokens?.value },
            column<Long>("cache_write_tokens", "bigint") {
                it.usage
                    ?.billing
                    ?.cacheWriteTokens
                    ?.value
            },
            column<Long>("cache_write_long_tokens", "bigint") {
                it.usage
                    ?.billing
                    ?.longCacheWriteTokens
                    ?.value
            },
            column<Long>("audio_tokens", "bigint") {
                it.usage
                    ?.billing
                    ?.audioTokens
                    ?.value
            },
            column<Long>("cost", "bigint") { it.priced?.cost?.picoUsd },
            column<UUID>("price_id", "uuid") {
                it.priced
                    ?.price
                    ?.id
                    ?.value
                    ?.toJavaUuid()
            },
            column<String>("unpriced_reason", "text") { (it.cost as? CallCost.Unpriced)?.reason?.stored() },
            column<Instant>("requested_at", "timestamptz") { it.call.id.request.receivedAt },
            column<Instant>("ended_at", "timestamptz") { it.endedAt.stored() },
        )

    /** One text for every batch size (ADR-021). */
    val INSERT: String =
        "INSERT INTO usage_ledger (${COLUMNS.joinToString { it.name }}) " +
            "SELECT * FROM unnest(${COLUMNS.joinToString { "CAST(:${it.name} AS ${it.type}[])" }}) " +
            "ON CONFLICT (request_id, call_index) DO NOTHING"

    fun arrays(events: List<UsageEvent>): Map<String, Any> = COLUMNS.associate { it.name to it.values(events) }

    private val UsageEvent.priced: CallCost.Priced? get() = cost as? CallCost.Priced

    // Written out, so renaming a constant cannot change stored data.
    private fun CallOperation.stored(): String =
        when (this) {
            CallOperation.CHAT -> "chat"
            CallOperation.EMBEDDINGS -> "embeddings"
        }

    private fun CallOutcome.stored(): String =
        when (this) {
            CallOutcome.ANSWERED -> "answered"
            CallOutcome.FAILED -> "failed"
            CallOutcome.CANCELLED -> "cancelled"
            CallOutcome.CRASHED -> "crashed"
        }

    private fun UnpricedReason.stored(): String =
        when (this) {
            UnpricedReason.CATALOG_NOT_LOADED -> "catalog_not_loaded"
            UnpricedReason.NO_PRICE -> "no_price"
            UnpricedReason.NO_RATE -> "no_rate"
            UnpricedReason.CACHE_TTL_UNKNOWN -> "cache_ttl_unknown"
            UnpricedReason.AUDIO_TOKENS -> "audio_tokens"
            UnpricedReason.INCONSISTENT_USAGE -> "inconsistent_usage"
            UnpricedReason.OVERFLOW -> "overflow"
            UnpricedReason.USAGE_UNKNOWN -> "usage_unknown"
        }
}
