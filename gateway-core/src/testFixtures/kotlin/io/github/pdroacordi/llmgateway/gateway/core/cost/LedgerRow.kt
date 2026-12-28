package io.github.pdroacordi.llmgateway.gateway.core.cost

import java.time.Instant
import java.time.temporal.ChronoUnit

/** A row of the ledger as SQL reads it: a price is only its ID there, so an event cannot be rebuilt from it. */
data class LedgerRow(
    val requestId: String,
    val callIndex: Int,
    val teamId: String,
    val operation: String,
    val outcome: String,
    val deployment: String,
    val provider: String,
    val model: String,
    val responseModel: String?,
    val serviceTier: String?,
    val usageEstimated: Boolean?,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cachedInputTokens: Long?,
    val cacheWriteTokens: Long?,
    val cacheWriteLongTokens: Long?,
    val audioTokens: Long?,
    val cost: Long?,
    val priceId: String?,
    val unpricedReason: String?,
    val requestedAt: Instant,
    val endedAt: Instant,
)

/** What the ledger must hold of this event. */
fun UsageEvent.toLedgerRow(): LedgerRow {
    val priced = cost as? CallCost.Priced
    return LedgerRow(
        requestId = call.id.request.toString(),
        callIndex = call.id.call.value,
        teamId = call.team.toString(),
        operation = call.operation.name.lowercase(),
        outcome = outcome.name.lowercase(),
        deployment = call.deployment.id.value,
        provider = call.deployment.provider.value,
        model = call.deployment.model.value,
        responseModel = responseModel?.value,
        serviceTier = usage?.billing?.tier?.value,
        usageEstimated = usage?.estimated,
        inputTokens = usage?.inputTokens?.value,
        outputTokens = usage?.outputTokens?.value,
        cachedInputTokens = usage?.cachedInputTokens?.value,
        cacheWriteTokens = usage?.billing?.cacheWriteTokens?.value,
        cacheWriteLongTokens = usage?.billing?.longCacheWriteTokens?.value,
        audioTokens = usage?.billing?.audioTokens?.value,
        cost = priced?.cost?.picoUsd,
        priceId = priced?.price?.id?.toString(),
        unpricedReason = (cost as? CallCost.Unpriced)?.reason?.name?.lowercase(),
        requestedAt = call.id.request.receivedAt,
        // timestamptz keeps microseconds.
        endedAt = endedAt.truncatedTo(ChronoUnit.MICROS),
    )
}
