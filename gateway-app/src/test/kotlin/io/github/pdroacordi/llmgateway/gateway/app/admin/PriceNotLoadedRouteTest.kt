package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryPriceStore
import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices
import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.web.reactive.server.WebTestClient

/** A replica that has not loaded a catalog yet. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["llmgw.test.price-store=none", "llmgw.prices.startup-timeout=100ms"],
)
@Import(PriceNotLoadedRouteTest.Wiring::class)
class PriceNotLoadedRouteTest(
    @LocalServerPort private val port: Int,
    @Autowired private val store: PriceStorePort,
) {
    private class NeverLoads(
        rows: InMemoryPriceStore,
    ) : PriceStorePort by rows {
        override suspend fun loadAll(): StoreResult<List<ModelPrice>> = StoreResult.Failed(PriceStoreUnavailable)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean
        @Primary
        fun neverLoads(): PriceStorePort = NeverLoads(InMemoryPriceStore())
    }

    @Test
    fun `in_effect is null, and the start went on`() {
        runBlocking { store.add(TestPrices.price(1)) }

        val body =
            WebTestClient
                .bindToServer()
                .baseUrl("http://127.0.0.1:$port")
                .build()
                .get()
                .uri("/admin/v1/prices")
                .header("Authorization", TestKeys.ADMIN_BEARER)
                .exchange()
                .expectStatus()
                .isOk
                .expectBody(String::class.java)
                .returnResult()
                .responseBody

        assertTrue("\"model\":\"mock-claude\"" in body.orEmpty()) { body.orEmpty() }
        assertTrue("\"in_effect\":null" in body.orEmpty()) { body.orEmpty() }
    }
}
