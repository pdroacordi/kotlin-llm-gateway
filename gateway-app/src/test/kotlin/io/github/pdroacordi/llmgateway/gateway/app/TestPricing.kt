package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceId
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceKey
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.cost.Rates
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * Prices [model] in this context, in USD per million tokens. In effect since 1970: a request ID keeps milliseconds, so
 * a price entered now could start after a request that follows it.
 */
internal fun PriceBook.price(
    store: PriceStorePort,
    model: String,
    input: String = "3",
    output: String = "15",
) {
    val key = PriceKey(ProviderId("openai"), ModelName(model), ServiceTier.STANDARD)
    val rates = Rates(TestPrices.rate(input), TestPrices.rate(output), null, null, null)
    val price = ModelPrice(PriceId(Uuid.random()), key, TokenCount(0), Instant.EPOCH, rates, Instant.EPOCH)
    runBlocking {
        store.add(price)
        check(refresh())
    }
}
