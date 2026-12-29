package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.cost.CostCalculator
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.time.Duration
import java.time.Instant

/** Two gateways on one database. */
@ExtendWith(OutputCaptureExtension::class)
class PriceRefreshAcrossReplicasTest {
    private fun replica(): ConfigurableApplicationContext =
        isolatedGateway().run(*replicaArguments(DATABASE, "--llmgw.prices.refresh-interval=1s"))

    private fun ConfigurableApplicationContext.isPriced(): Boolean =
        getBean(CostCalculator::class.java).cost(MOCK, Usage(TokenCount(1), TokenCount(1)), Instant.now()) is
            CallCost.Priced

    private fun ConfigurableApplicationContext.add() {
        WebTestClient
            .bindToServer()
            .baseUrl("http://127.0.0.1:${environment.getProperty("local.server.port")}")
            .build()
            .post()
            .uri("/admin/v1/prices")
            .contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", TestKeys.ADMIN_BEARER)
            .bodyValue(priceBody(MOCK.model.value).encodeToByteArray())
            .exchange()
            .expectStatus()
            .isCreated
    }

    @Test
    fun `a price added on one gateway reaches the other within the interval`(output: CapturedOutput) {
        var started = 0
        replica().use { here ->
            replica().use { there ->
                // A cold first connection can pass the store's deadline; the start tries again.
                started = output.all.length
                assertFalse(there.isPriced())

                here.add()

                assertTrue(here.isPriced())
                await()
                    .atMost(Duration.ofSeconds(2))
                    .pollInterval(Duration.ofMillis(50))
                    .until { there.isPriced() }
            }
        }
        assertFalse("Price store unavailable" in output.all.substring(started)) { "a shutdown must fail no refresh" }
        assertFalse("Price catalog" in output.all) { output.all }
    }

    private companion object {
        val MOCK = Deployment(DeploymentId("openai"), ProviderId("openai"), ModelName("mock-across"))
        val DATABASE = SharedPostgres.database("price_replicas")
    }
}
