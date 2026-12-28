package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** This suite sees no `src/test` classes, so it has its own; `llmgw.test.usage-ledger=postgres` turns it off. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.usage-ledger", havingValue = "memory", matchIfMissing = true)
class InMemoryUsageLedgerWiring {
    @Bean
    @Primary
    fun inMemoryUsageLedger(): InMemoryUsageLedger = InMemoryUsageLedger()
}
