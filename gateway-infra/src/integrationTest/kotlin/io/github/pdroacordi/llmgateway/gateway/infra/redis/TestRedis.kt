package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.testsupport.SharedRedis
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What the Redis suites share: the production connection, opened, and a plain one to look at keys. */
internal object TestRedis {
    /** Long: a slow machine must not turn a decision into an outage. */
    val PATIENT = 5.seconds

    val commands: RedisCommands<String, String> by lazy { connect(SharedRedis.uri).sync() }

    fun connect(uri: String): StatefulRedisConnection<String, String> = RedisClient.create(uri).connect()

    fun connection(
        uri: String = SharedRedis.uri,
        connectTimeout: Duration = PATIENT,
    ): RedisConnection<String> = RedisConnection.ofText(RedisSettings(uri, null, null, connectTimeout))

    fun bytes(
        uri: String = SharedRedis.uri,
        connectTimeout: Duration = PATIENT,
    ): RedisConnection<ByteArray> = RedisConnection.ofBytes(RedisSettings(uri, null, null, connectTimeout))

    fun opened(uri: String = SharedRedis.uri): RedisConnection<String> =
        connection(uri).also { runBlocking { it.open() } }
}
