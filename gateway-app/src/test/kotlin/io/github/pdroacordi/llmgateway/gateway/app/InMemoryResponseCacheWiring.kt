package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.cache.InMemoryResponseCache
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** Scanned on purpose: every context gets the fake, so a reply is stored in a test with no Redis. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.response-cache", havingValue = "memory", matchIfMissing = true)
class InMemoryResponseCacheWiring {
    @Bean
    @Primary
    fun inMemoryResponseCache(): InMemoryResponseCache = InMemoryResponseCache()
}
