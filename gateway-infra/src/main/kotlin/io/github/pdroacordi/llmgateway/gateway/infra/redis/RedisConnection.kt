package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.lettuce.core.ClientOptions
import io.lettuce.core.MaintNotificationsConfig
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCredentials
import io.lettuce.core.RedisCredentialsProvider
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.RedisCodec
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.resource.ClientResources
import io.lettuce.core.resource.Delay
import io.lettuce.core.resource.NettyCustomizer
import io.netty.channel.Channel
import kotlinx.coroutines.reactor.awaitSingle
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

class RedisSettings(
    /** Holds no user or password: it could be printed. */
    val uri: String,
    val username: String?,
    val password: String?,
    val connectTimeout: Duration,
)

/**
 * One connection, shared by every caller. While it is down a command fails at once, and no command is ever sent twice:
 * a repeated charge would count twice (RL-01 section 5). [V] is what a value is read as. The channel and its silence
 * are this connection's alone, so each instance has a client of its own.
 */
class RedisConnection<V> private constructor(
    settings: RedisSettings,
    private val codec: RedisCodec<String, V>,
    time: TimeSource,
) : AutoCloseable {
    private val silence = SilenceWatch(time, MAX_SILENCE)

    @Volatile
    private var channel: Channel? = null
    private val address = address(settings)
    private val connectTimeout = settings.connectTimeout.toJavaDuration()
    private val resources: ClientResources =
        ClientResources
            .builder()
            .ioThreadPoolSize(THREADS)
            .computationThreadPoolSize(THREADS)
            .reconnectDelay(
                Delay.exponential(MIN_RECONNECT_DELAY.toJavaDuration(), MAX_RECONNECT_DELAY.toJavaDuration(), 2, UNIT),
            ).nettyCustomizer(
                object : NettyCustomizer {
                    override fun afterChannelInitialized(channel: Channel) {
                        this@RedisConnection.channel = channel
                        silence.heard()
                    }
                },
            ).build()
    private val client = RedisClient.create(resources).also { it.options = options(settings) }

    @Volatile
    private var opening: CompletableFuture<StatefulRedisConnection<String, V>>? = null

    /**
     * Throws when there is no connection within the connect timeout. Lettuce reconnects by itself only after a first
     * success, so a caller repeats this until then.
     */
    suspend fun open() {
        // Not cancelled by the deadline: an attempt that succeeds late is the one the next call finds.
        Mono
            .fromFuture({ Outcome.of(attempt()) }, true)
            .timeout(connectTimeout)
            .publishOn(Schedulers.parallel())
            .awaitSingle()
            .getOrThrow()
    }

    @Synchronized
    private fun attempt(): CompletableFuture<StatefulRedisConnection<String, V>> {
        val current = opening
        if (current != null && !current.isCompletedExceptionally) return current
        val next = client.connectAsync(codec, address).toCompletableFuture()
        opening = next
        return next
    }

    /** Sent on subscription, which fails while there has been no first connection. */
    internal fun <T : Any> send(command: (RedisAsyncCommands<String, V>) -> CompletionStage<T>): Mono<Outcome<T>> =
        // Nothing cancels the command: its late answer tells a slow Redis from one that vanished.
        Mono.fromFuture(
            { Outcome.of(command(commands())).whenComplete { outcome, _ -> if (outcome.isAnswer) silence.heard() } },
            true,
        )

    /**
     * Throws when Redis does not answer [sent] within [timeout]; its commands may then have been applied. The deadline
     * is Reactor's, because `withTimeout` resumes where BlockHound does not look
     * (docs/knowledge/bugs/team-store-timeout-resumes-on-default-executor.md).
     */
    internal suspend fun <T : Any> answer(
        sent: Mono<Outcome<T>>,
        timeout: Duration,
    ): Outcome<T> =
        sent
            .timeout(timeout.toJavaDuration())
            .doOnError(TimeoutException::class.java) { timedOut() }
            // Off the one thread that reads Redis, which would otherwise write every reply that follows.
            .publishOn(Schedulers.parallel())
            .awaitSingle()

    private fun commands(): RedisAsyncCommands<String, V> {
        val opened = opening?.takeIf { it.isDone && !it.isCompletedExceptionally }?.join()
        return opened?.async() ?: throw RedisException("Not connected yet")
    }

    /**
     * After [MAX_SILENCE] of no answer the connection is closed, without waiting, and
     * Lettuce opens a new one (docs/knowledge/bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic.md).
     */
    private fun timedOut() {
        if (silence.timedOut()) channel?.close()
    }

    /** Blocks for a moment, so it is for a shutdown thread only. */
    override fun close() {
        client.shutdown(0, CLOSE_TIMEOUT.inWholeMilliseconds, UNIT)
        resources
            .shutdown(0, CLOSE_TIMEOUT.inWholeMilliseconds, UNIT)
            .await(CLOSE_TIMEOUT.inWholeMilliseconds, UNIT)
    }

    companion object {
        fun ofText(
            settings: RedisSettings,
            time: TimeSource = TimeSource.Monotonic,
        ): RedisConnection<String> = RedisConnection(settings, StringCodec.UTF8, time)

        fun ofBytes(
            settings: RedisSettings,
            time: TimeSource = TimeSource.Monotonic,
        ): RedisConnection<ByteArray> =
            RedisConnection(settings, RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE), time)

        /** Lettuce's minimum; one connection uses one of them. */
        private const val THREADS = 2
        private const val REQUEST_QUEUE_SIZE = 10_000
        private const val KEEP_ALIVE_PROBES = 3
        private val MAX_SILENCE = 5.seconds
        private val KEEP_ALIVE_IDLE = 5.seconds
        private val KEEP_ALIVE_INTERVAL = 1.seconds
        private val MIN_RECONNECT_DELAY = 50.milliseconds
        private val MAX_RECONNECT_DELAY = 1.seconds
        private val CLOSE_TIMEOUT = 1.seconds
        private val UNIT = TimeUnit.MILLISECONDS

        private fun address(settings: RedisSettings): RedisURI =
            RedisURI.create(settings.uri).apply {
                // Bounds the handshake, on a reconnect too. Commands have their caller's deadline.
                timeout = settings.connectTimeout.toJavaDuration()
                settings.password?.let {
                    credentialsProvider = RedisCredentialsProvider.from { RedisCredentials.just(settings.username, it) }
                }
            }

        private fun options(settings: RedisSettings): ClientOptions =
            ClientOptions
                .builder()
                // The default queues commands while disconnected: callers would wait, and charges be sent later.
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                // The default repeats a command whose write failed.
                .replayFilter { true }
                // Unbounded by default, so a hung Redis would fill the heap.
                .requestQueueSize(REQUEST_QUEUE_SIZE)
                // By default every command starts a timer of its own.
                .timeoutOptions(TimeoutOptions.builder().timeoutCommands(false).build())
                // On by default, and it sends a command that open-source Redis may not know.
                .maintNotificationsConfig(MaintNotificationsConfig.disabled())
                .socketOptions(
                    SocketOptions
                        .builder()
                        .connectTimeout(settings.connectTimeout.toJavaDuration())
                        // For an idle connection: no probe is sent while a command is unacknowledged.
                        .keepAlive(
                            SocketOptions.KeepAliveOptions
                                .builder()
                                .enable()
                                .idle(KEEP_ALIVE_IDLE.toJavaDuration())
                                .interval(KEEP_ALIVE_INTERVAL.toJavaDuration())
                                .count(KEEP_ALIVE_PROBES)
                                .build(),
                        ).build(),
                ).build()
    }
}
