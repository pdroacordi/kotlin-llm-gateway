package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.RateLimitWebFilter
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RateLimiterPort
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.infra.ratelimit.BufferedTokenCharges
import io.github.pdroacordi.llmgateway.gateway.infra.redis.RedisConnection
import io.github.pdroacordi.llmgateway.gateway.infra.redis.RedisRateLimiter
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.time.toKotlinDuration

/** The only place that names the limiter's adapters (ARCH-12). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RedisProperties::class, RateLimitProperties::class)
class RateLimitConfiguration {
    @Bean
    fun redisConnection(properties: RedisProperties): RedisConnection<String> =
        RedisConnection.ofText(properties.toSettings())

    @Bean
    fun redisRateLimiter(
        connection: RedisConnection<String>,
        properties: RateLimitProperties,
    ): RedisRateLimiter {
        properties.validate()
        return RedisRateLimiter(connection, properties.timeout.toKotlinDuration())
    }

    @Bean
    fun redisWarmup(
        limiter: RedisRateLimiter,
        properties: RedisProperties,
    ): RedisWarmup = RedisWarmup(properties.connectTimeout.toKotlinDuration(), attempt = limiter::warmUp)

    @Bean
    fun teamRateLimiter(
        book: TeamSettingsBook,
        port: RateLimiterPort,
        properties: RateLimitProperties,
    ): TeamRateLimiter {
        // Either bean can be made first.
        properties.validate()
        return TeamRateLimiter(book, port, properties.defaults())
    }

    // Spring closes it before the connection its limiter uses, so the last charges have it.
    @Bean
    fun bufferedTokenCharges(limiter: TeamRateLimiter): BufferedTokenCharges = BufferedTokenCharges(limiter)

    @Bean
    fun rateLimitWebFilter(limiter: TeamRateLimiter): RateLimitWebFilter = RateLimitWebFilter(limiter)
}
