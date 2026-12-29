package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.cost.CallMeter
import io.github.pdroacordi.llmgateway.gateway.core.cost.CostCalculator
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageSinks
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSink
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSinkConfig
import io.github.pdroacordi.llmgateway.gateway.infra.postgres.PostgresUsageLedger
import io.github.pdroacordi.llmgateway.gateway.infra.ratelimit.BufferedTokenCharges
import io.r2dbc.spi.ConnectionFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import kotlin.time.toKotlinDuration

/** The only place that names the usage ledger's adapters (ARCH-12). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UsageLedgerProperties::class)
class UsageLedgerConfiguration {
    @Bean
    fun usageLedgerPort(
        connections: ConnectionFactory,
        properties: UsageLedgerProperties,
    ): UsageLedgerPort {
        properties.validate()
        return PostgresUsageLedger(connections, properties.storeTimeout.toKotlinDuration())
    }

    // The ledger as a parameter makes Spring close the sink before it and the pool, so the last writes have both.
    @Bean
    fun usageSink(
        ledger: UsageLedgerPort,
        properties: UsageLedgerProperties,
    ): BufferedUsageSink =
        BufferedUsageSink(
            ledger,
            BufferedUsageSinkConfig(properties.bufferSize, properties.shutdownTimeout.toKotlinDuration()),
        )

    @Bean
    fun callMeter(
        calculator: CostCalculator,
        ledger: BufferedUsageSink,
        charges: BufferedTokenCharges,
        clock: Clock,
    ): CallMeter = CallMeter(calculator, UsageSinks(ledger, charges::record), clock)
}
