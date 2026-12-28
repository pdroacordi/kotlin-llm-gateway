package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryPriceStore
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** Scanned on purpose: every context gets the fake, or each would try a closed port for `startup-timeout`. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.price-store", havingValue = "memory", matchIfMissing = true)
class InMemoryPriceStoreWiring {
    @Bean
    @Primary
    fun inMemoryPriceStore(): InMemoryPriceStore = InMemoryPriceStore()
}
