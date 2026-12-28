package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import java.time.Instant

/** Immutable, and built once per snapshot (ADR-COST-01-007). */
class PriceCatalog(
    prices: List<ModelPrice>,
) {
    private class Band(
        val above: Long,
        val latestFirst: List<ModelPrice>,
    )

    // Highest threshold first.
    private val bands: Map<PriceKey, List<Band>> =
        prices.groupBy { it.key }.mapValues { (_, rows) ->
            rows
                .groupBy { it.aboveInputTokens.value }
                .map { (above, band) -> Band(above, band.sortedWith(LATEST_FIRST)) }
                .sortedByDescending { it.above }
        }

    /** [inputTokens] counts cached and written tokens too, as the providers' thresholds do. */
    fun inEffect(
        key: PriceKey,
        inputTokens: TokenCount,
        at: Instant,
    ): ModelPrice? =
        bands[key]
            .orEmpty()
            .filter { it.above == 0L || it.above < inputTokens.value }
            .firstNotNullOfOrNull { band -> band.latestFirst.firstOrNull { !it.effectiveFrom.isAfter(at) } }

    private companion object {
        // Equal starts: the later row, which its UUIDv7 says, corrects the earlier one (ADR-COST-01-006).
        val LATEST_FIRST: Comparator<ModelPrice> =
            compareByDescending<ModelPrice> { it.effectiveFrom }.thenByDescending { it.id.value }
    }
}
