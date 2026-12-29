package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.app.auth.AuthProperties
import io.github.pdroacordi.llmgateway.gateway.app.cache.CachedReplyJson
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKeys
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReplyCodec
import io.github.pdroacordi.llmgateway.gateway.core.cache.ReplyWrites
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.infra.cache.BufferedReplyWrites
import io.github.pdroacordi.llmgateway.gateway.infra.redis.RedisConnection
import io.github.pdroacordi.llmgateway.gateway.infra.redis.RedisResponseCache
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import kotlin.time.toKotlinDuration

/** The only place that names the response cache's adapters (ARCH-12). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RedisProperties::class, CacheProperties::class)
class CacheConfiguration(
    private val teams: TeamSettingsBook,
) {
    // Not the limiter's: Redis answers a connection in order, and a large reply would hold back a decision.
    @Bean
    fun cacheRedisConnection(properties: RedisProperties): RedisConnection<ByteArray> =
        RedisConnection.ofBytes(properties.toSettings())

    @Bean
    fun redisResponseCache(
        connection: RedisConnection<ByteArray>,
        properties: CacheProperties,
    ): RedisResponseCache {
        properties.validate()
        return RedisResponseCache(connection, properties.lookupTimeout.toKotlinDuration())
    }

    @Bean
    fun cacheRedisWarmup(
        cache: RedisResponseCache,
        properties: RedisProperties,
    ): RedisWarmup = RedisWarmup(properties.connectTimeout.toKotlinDuration(), attempt = cache::warmUp)

    @Bean
    fun cachedReplyCodec(mapper: JsonMapper): CachedReplyCodec = CachedReplyJson(mapper)

    @Bean
    fun bufferedReplyWrites(
        port: ResponseCachePort,
        codec: CachedReplyCodec,
        properties: CacheProperties,
    ): BufferedReplyWrites {
        // Either bean can be made first.
        properties.validate()
        return BufferedReplyWrites(port, codec, teams, properties.maxEntrySize.toBytes().toInt())
    }

    @Bean
    fun cacheKeys(properties: AuthProperties): CacheKeys {
        properties.validate()
        return CacheKeys(properties.hmacSecret.reveal().encodeToByteArray())
    }

    @Bean
    fun responseCache(
        keys: CacheKeys,
        port: ResponseCachePort,
        codec: CachedReplyCodec,
        writes: ReplyWrites,
        clock: Clock,
    ): ResponseCache = ResponseCache(teams, keys, port, codec, writes, clock)
}
