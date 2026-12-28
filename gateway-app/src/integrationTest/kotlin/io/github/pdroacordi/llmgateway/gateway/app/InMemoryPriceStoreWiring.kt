package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryPriceStore
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** This suite sees no `src/test` classes, so it has its own; `llmgw.test.price-store=postgres` turns it off. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.price-store", havingValue = "memory", matchIfMissing = true)
class InMemoryPriceStoreWiring {
    @Bean
    @Primary
    fun inMemoryPriceStore(): InMemoryPriceStore = InMemoryPriceStore()
}
