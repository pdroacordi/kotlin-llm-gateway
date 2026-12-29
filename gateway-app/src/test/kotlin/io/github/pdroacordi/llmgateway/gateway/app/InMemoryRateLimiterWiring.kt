package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.InMemoryRateLimiter
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

/** Scanned on purpose: every context gets the fake, so a limit holds in a test with no Redis. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("llmgw.test.rate-limiter", havingValue = "memory", matchIfMissing = true)
class InMemoryRateLimiterWiring {
    @Bean
    @Primary
    fun inMemoryRateLimiter(): InMemoryRateLimiter = InMemoryRateLimiter()
}
