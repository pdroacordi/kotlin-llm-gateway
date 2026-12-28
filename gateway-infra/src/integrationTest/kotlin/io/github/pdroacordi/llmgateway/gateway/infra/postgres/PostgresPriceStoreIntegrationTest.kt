package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStoreContract
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.junit.jupiter.api.BeforeEach
import kotlin.time.Duration.Companion.seconds

class PostgresPriceStoreIntegrationTest : PriceStoreContract() {
    @BeforeEach
    fun empty() {
        TestPostgres.execute(DATABASE, "TRUNCATE model_prices")
    }

    override fun store(): PriceStorePort = PostgresPriceStore(POOL, 5.seconds)

    private companion object {
        val DATABASE = SharedPostgres.database("price_store_contract").also { TestPostgres.migrate(it) }
        val POOL = TestPostgres.pool(DATABASE)
    }
}
