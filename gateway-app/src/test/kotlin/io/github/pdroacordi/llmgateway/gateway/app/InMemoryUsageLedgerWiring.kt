package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** Scanned on purpose: every context gets the fake, or each would retry a closed port until it closes. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.usage-ledger", havingValue = "memory", matchIfMissing = true)
class InMemoryUsageLedgerWiring {
    @Bean
    @Primary
    fun inMemoryUsageLedger(): InMemoryUsageLedger = InMemoryUsageLedger()
}
