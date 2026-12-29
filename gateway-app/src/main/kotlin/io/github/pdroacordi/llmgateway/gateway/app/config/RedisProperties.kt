package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.infra.redis.RedisSettings
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import kotlin.time.toKotlinDuration

/** `llmgw.redis.*` (RL-01 section 5). Not a data class: a `toString` would print the password. */
@ConfigurationProperties("llmgw.redis")
class RedisProperties(
    val uri: String,
    /** Blank: the default user. */
    val username: String?,
    /** Blank: no authentication. */
    val password: String?,
    val connectTimeout: Duration,
) {
    fun toSettings(): RedisSettings {
        // The value is never quoted: it could hold a password.
        check(isPlainAddress()) {
            "$PREFIX.uri must be redis:// or rediss:// with a host, and no user, password or query; use " +
                "LLMGW_REDIS_USERNAME and LLMGW_REDIS_PASSWORD."
        }
        check(connectTimeout.isPositive && connectTimeout <= MAX_CONNECT_TIMEOUT) {
            "$PREFIX.connect-timeout must be positive and at most 10s."
        }
        return RedisSettings(
            uri,
            username?.takeIf(String::isNotBlank),
            password?.takeIf(String::isNotBlank),
            connectTimeout.toKotlinDuration(),
        )
    }

    private fun isPlainAddress(): Boolean =
        try {
            val address = URI(uri)
            address.scheme in SCHEMES && address.host != null && address.rawUserInfo == null && address.rawQuery == null
        } catch (_: URISyntaxException) {
            false
        }

    private companion object {
        const val PREFIX = "llmgw.redis"
        val SCHEMES = setOf("redis", "rediss")
        val MAX_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}
