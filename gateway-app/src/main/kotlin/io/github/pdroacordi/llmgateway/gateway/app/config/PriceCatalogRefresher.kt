package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration

/** Until the first load succeeds, calls are unpriced. */
class PriceCatalogRefresher(
    book: PriceBook,
    interval: Duration,
    startupTimeout: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SnapshotRefresher(Snapshot("Price catalog", "new prices", book::refresh), interval, startupTimeout, dispatcher)
