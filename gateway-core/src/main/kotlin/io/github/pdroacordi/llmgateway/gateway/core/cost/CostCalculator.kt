package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import java.math.BigInteger
import java.time.Instant

class CostCalculator(
    private val catalog: () -> PriceCatalog?,
) {
    /** Total: every [usage] gives a value, never an exception. No I/O, so it works where nothing may suspend. */
    fun cost(
        deployment: Deployment,
        usage: Usage,
        at: Instant,
    ): CallCost {
        val prices = catalog() ?: return unpriced(UnpricedReason.CATALOG_NOT_LOADED)
        val key = PriceKey(deployment.provider, deployment.model, usage.billing.tier)
        val price = prices.inEffect(key, usage.inputTokens, at)
        return when {
            usage.billing.audioTokens.value > 0 -> unpriced(UnpricedReason.AUDIO_TOKENS)
            !usage.isConsistent() -> unpriced(UnpricedReason.INCONSISTENT_USAGE)
            price == null -> unpriced(UnpricedReason.NO_PRICE)
            else -> charge(usage, price)
        }
    }

    private fun Usage.isConsistent(): Boolean {
        val cached = cachedInputTokens?.value ?: 0
        val writes = billing.cacheWriteTokens.value
        val longWrites = billing.longCacheWriteTokens?.value ?: 0
        // A subtraction, because the sum can overflow.
        return cached <= inputTokens.value && writes <= inputTokens.value - cached && longWrites <= writes
    }

    private fun charge(
        usage: Usage,
        price: ModelPrice,
    ): CallCost {
        val rates = price.rates
        val cached = usage.cachedInputTokens?.value ?: 0
        val writes = usage.billing.cacheWriteTokens.value
        val split = usage.billing.longCacheWriteTokens?.value
        // With no split, every write is charged as short, which is right only when no other rate could apply.
        val longWrites = split ?: 0
        // Reasoning tokens are already in the output count.
        val lines =
            listOf(
                Line(usage.inputTokens.value - cached - writes, rates.input),
                Line(cached, rates.cacheRead),
                Line(writes - longWrites, rates.cacheWrite),
                Line(longWrites, rates.cacheWriteLong),
                Line(usage.outputTokens.value, rates.output),
            )
        return when {
            lines.any { it.tokens > 0 && it.rate == null } -> unpriced(UnpricedReason.NO_RATE)
            writes > 0 && split == null && rates.writeRatesDiffer() -> unpriced(UnpricedReason.CACHE_TTL_UNKNOWN)
            else -> priced(lines.sumOf { it.picoUsd() }, price)
        }
    }

    private class Line(
        val tokens: Long,
        val rate: RatePerToken?,
    ) {
        fun picoUsd(): BigInteger = tokens.toBigInteger() * (rate?.picoUsd ?: 0).toBigInteger()
    }

    private fun Rates.writeRatesDiffer(): Boolean = cacheWriteLong != null && cacheWriteLong != cacheWrite

    private fun priced(
        picoUsd: BigInteger,
        price: ModelPrice,
    ): CallCost =
        if (picoUsd.bitLength() < Long.SIZE_BITS) {
            CallCost.Priced(Cost(picoUsd.toLong()), price)
        } else {
            unpriced(UnpricedReason.OVERFLOW)
        }

    private fun unpriced(reason: UnpricedReason): CallCost = CallCost.Unpriced(reason)
}
