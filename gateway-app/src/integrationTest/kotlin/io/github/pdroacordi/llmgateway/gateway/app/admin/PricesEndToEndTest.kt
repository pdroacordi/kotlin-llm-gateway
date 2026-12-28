package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.cost.CostCalculator
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.infra.postgres.PostgresPriceStore
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import kotlinx.coroutines.reactor.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import reactor.core.scheduler.Schedulers
import java.time.Instant

/** From the admin API to a cost, through the real table. The prices are invented. */
class PricesEndToEndTest(
    @Autowired private val calculator: CostCalculator,
    @Autowired private val store: PriceStorePort,
    @Autowired private val book: PriceBook,
) : PostgresBackedTest() {
    private fun add(model: String) {
        admin
            .post()
            .uri("/admin/v1/prices")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(priceBody(model).encodeToByteArray())
            .exchange()
            .expectStatus()
            .isCreated
    }

    private fun CostCalculator.picoUsd(model: String): Long? {
        val deployment = Deployment(DeploymentId("openai"), ProviderId("openai"), ModelName(model))
        val cost = cost(deployment, Usage(TokenCount(10), TokenCount(2)), Instant.now())
        return (cost as? CallCost.Priced)?.cost?.picoUsd
    }

    @Test
    fun `the real store is the one in use`() {
        assertTrue(store is PostgresPriceStore) { store::class.toString() }
    }

    @Test
    fun `a price entered over HTTP prices that model at once, and in a gateway started later`() {
        val model = uniqueName()
        assertEquals(null, calculator.picoUsd(model))

        add(model)

        assertEquals(COST, calculator.picoUsd(model))
        isolatedGateway().run(*replicaArguments(DATABASE)).use { later ->
            assertEquals(COST, later.getBean(CostCalculator::class.java).picoUsd(model))
        }
    }

    // BlockHound does not watch Dispatchers.Default, where the refresher runs, so this uses threads it does watch.
    @Test
    fun `a full load never blocks its thread`() {
        add(uniqueName())

        val loaded = runBlocking(Schedulers.parallel().asCoroutineDispatcher()) { book.refresh() }

        assertTrue(loaded)
    }

    private companion object {
        // 10 tokens at 3 USD per million and 2 at 15.
        const val COST = 60_000_000L
        val DATABASE = SharedPostgres.database("prices_end_to_end")

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
        }
    }
}
