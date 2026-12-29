package io.github.pdroacordi.llmgateway.gateway.infra.cache

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheRead
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReplyCodec
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** On virtual time: the writer runs on the test's scheduler, so nothing happens until the clock moves. */
@OptIn(ExperimentalCoroutinesApi::class)
class BufferedReplyWritesTest {
    /** Keeps each store asked for, then answers as [answer] says. */
    private class ScriptedPort : ResponseCachePort {
        val asked = mutableListOf<Triple<String, String, CacheTtl>>()
        var answer: suspend () -> Boolean = { true }

        override suspend fun find(key: CacheKey): CacheRead = error("not asked here")

        override suspend fun store(
            key: CacheKey,
            bytes: ByteArray,
            ttl: CacheTtl,
        ): Boolean {
            asked += Triple(key.digest, bytes.decodeToString(), ttl)
            return answer()
        }

        override suspend fun deleteAll(team: TeamId): StoreResult<Long> = error("not asked here")
    }

    /** The answer's text, as UTF-8. */
    private class TextCodec : CachedReplyCodec {
        var encoded = 0
        var broken = false

        override fun encode(reply: CachedReply): ByteArray {
            encoded += 1
            check(!broken) { "canary" }
            return reply.completion.choices
                .first()
                .message.content
                .orEmpty()
                .encodeToByteArray()
        }

        override fun decode(bytes: ByteArray): CachedReply? = error("not asked here")
    }

    private val port = ScriptedPort()
    private val codec = TextCodec()
    private val store = InMemoryTeamStore().also { it.seed(TestKeys.hasher()) }
    private val teams = TeamSettingsBook(store)
    private val opened = mutableListOf<BufferedReplyWrites>()
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(BufferedReplyWrites::class.java) as Logger

    @BeforeEach
    fun listen() {
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(log)
    }

    private suspend fun lifetime(ttl: CacheTtl?) {
        store.setCacheTtl(TestKeys.TEAM_ID, ttl)
        teams.refresh()
    }

    private fun writeTest(body: suspend TestScope.() -> Unit) =
        runTest {
            lifetime(HOUR)
            try {
                body()
            } finally {
                opened.forEach { it.close() }
            }
        }

    private fun TestScope.writes(): BufferedReplyWrites =
        BufferedReplyWrites(port, codec, teams, MAX_ENTRY, StandardTestDispatcher(testScheduler), testTimeSource).also {
            opened += it
            runCurrent()
        }

    private fun reply(
        text: String,
        extras: JsonValue.Object = JsonValue.Object.EMPTY,
    ): CachedReply {
        val deployment = Deployment(DeploymentId("d"), ProviderId("p"), ModelName("m"))
        val choice = ChatChoice(0, AssistantMessage(text, extras), FinishReason("stop"))
        val completion = ChatCompletion("id", 1, ModelName("m"), listOf(choice))
        return CachedReply(deployment, completion, Usage(TokenCount(1), TokenCount(1)), Instant.EPOCH)
    }

    private fun BufferedReplyWrites.offer(
        name: String,
        reply: CachedReply = reply(name),
        ttl: CacheTtl = HOUR,
    ) = offer(CacheKey(TestKeys.TEAM_ID, name), reply, ttl)

    private fun BufferedReplyWrites.dropped(why: ReplyDrop): Long = stats().dropped.getValue(why)

    private fun BufferedReplyWrites.assertBalanced(offered: Long) {
        val stats = stats()
        assertEquals(offered, stats.offered) { "$stats" }
        assertEquals(offered, stats.run { stored + waiting + dropped.values.sum() }) { "$stats" }
    }

    @Test
    fun `a reply is written at once, and never by the caller`() =
        writeTest {
            val writes = writes()

            writes.offer("a", ttl = CacheTtl(5))
            assertEquals(0, codec.encoded)
            runCurrent()

            assertEquals(listOf(Triple("a", "a", CacheTtl(5))), port.asked)
            assertEquals(1, writes.stats().stored)
            writes.assertBalanced(offered = 1)
        }

    @Test
    fun `a full queue drops and counts, and offering still returns at once`() =
        writeTest {
            port.answer = { awaitCancellation() }
            val writes = writes()
            writes.offer("in flight")
            runCurrent()

            repeat(70) { writes.offer("$it") }

            assertEquals(6, writes.dropped(ReplyDrop.BUFFER_FULL))
            assertEquals(65, writes.stats().waiting)
            assertEquals(0, currentTime)
            writes.assertBalanced(offered = 71)
        }

    @Test
    fun `a reply that cannot fit never enters the queue`() =
        writeTest {
            port.answer = { awaitCancellation() }
            val writes = writes()
            writes.offer("in flight")
            runCurrent()

            val arguments = JsonValue.Object(mapOf("tool_calls" to JsonValue.Text("x".repeat(MAX_ENTRY))))
            repeat(100) {
                writes.offer("text", reply("x".repeat(MAX_ENTRY + 1)))
                writes.offer("arguments", reply("", arguments))
            }

            assertEquals(200, writes.dropped(ReplyDrop.TOO_LARGE))
            assertEquals(0, writes.dropped(ReplyDrop.BUFFER_FULL))
            assertEquals(1, codec.encoded)
            writes.assertBalanced(offered = 201)
        }

    @Test
    fun `a reply that is too large only in bytes is encoded and not stored`() =
        writeTest {
            val writes = writes()

            // Two bytes a character.
            writes.offer("wide", reply("\u00e9".repeat(MAX_ENTRY - 10)))
            writes.offer("fits", reply("e".repeat(MAX_ENTRY - 10)))
            runCurrent()

            assertEquals(listOf("fits"), port.asked.map { it.first })
            assertEquals(1, writes.dropped(ReplyDrop.TOO_LARGE))
            writes.assertBalanced(offered = 2)
        }

    @Test
    fun `a store that hangs costs its own deadline per reply, once each, and no caller`() =
        writeTest {
            port.answer = {
                delay(1.seconds)
                false
            }
            val writes = writes()

            repeat(3) { writes.offer("$it") }
            assertEquals(0, currentTime)
            advanceTimeBy(3.seconds)
            runCurrent()

            assertEquals(listOf("0", "1", "2"), port.asked.map { it.first })
            assertEquals(3, writes.dropped(ReplyDrop.FAILED))
            port.answer = { true }
            writes.offer("later")
            runCurrent()
            assertEquals(1, writes.stats().stored)
            writes.assertBalanced(offered = 4)
        }

    @Test
    fun `a team that turned its cache off while a reply waited does not have it written`() =
        writeTest {
            port.answer = {
                delay(1.seconds)
                true
            }
            val writes = writes()
            writes.offer("in flight")
            writes.offer("waiting")
            runCurrent()

            lifetime(null)
            advanceTimeBy(5.seconds)

            assertEquals(listOf("in flight"), port.asked.map { it.first })
            assertEquals(1, writes.dropped(ReplyDrop.TURNED_OFF))
            writes.assertBalanced(offered = 2)
        }

    @Test
    fun `a lifetime shortened while a reply waited is the one it is stored with`() =
        writeTest {
            val writes = writes()
            writes.offer("a")

            lifetime(CacheTtl(60))
            runCurrent()

            assertEquals(CacheTtl(60), port.asked.single().third)
        }

    @Test
    fun `the time a reply waited is taken from its lifetime`() =
        writeTest {
            port.answer = {
                delay(1.seconds)
                true
            }
            val writes = writes()
            repeat(3) { writes.offer("$it") }
            writes.offer("short", ttl = CacheTtl(10))
            advanceTimeBy(5.seconds)

            assertEquals(listOf(3600, 3599, 3598, 7), port.asked.map { it.third.seconds })
        }

    @Test
    fun `a reply that waited for its whole lifetime is dropped and counted, and one that did not is stored`() =
        writeTest {
            port.answer = {
                delay(1.seconds)
                true
            }
            val writes = writes()
            repeat(3) { writes.offer("$it") }
            writes.offer("over", ttl = CacheTtl(3))
            writes.offer("one second left", ttl = CacheTtl(4))
            advanceTimeBy(10.seconds)

            assertEquals(listOf("0", "1", "2", "one second left"), port.asked.map { it.first })
            assertEquals(CacheTtl(1), port.asked.last().third)
            assertEquals(1, writes.dropped(ReplyDrop.EXPIRED))
            writes.assertBalanced(offered = 5)
        }

    // Whole seconds are taken: a lifetime of 1 s would otherwise never be stored.
    @Test
    fun `a wait of less than a second takes nothing`() =
        writeTest {
            port.answer = {
                delay(999.milliseconds)
                true
            }
            val writes = writes()
            writes.offer("first")
            writes.offer("second", ttl = CacheTtl(1))
            advanceTimeBy(5.seconds)

            assertEquals(CacheTtl(1), port.asked.last().third)
            assertEquals(2, writes.stats().stored)
        }

    @Test
    fun `closing returns at once, writes nothing more and counts what waited`() =
        writeTest {
            port.answer = { awaitCancellation() }
            val writes = writes()
            repeat(4) { writes.offer("$it") }
            runCurrent()

            writes.close()
            assertEquals(0, currentTime)
            runCurrent()
            writes.offer("after")

            assertEquals(1, port.asked.size)
            assertEquals(5, writes.dropped(ReplyDrop.SHUTDOWN))
            assertEquals(0, writes.stats().waiting)
            writes.assertBalanced(offered = 5)
        }

    @Test
    fun `a bug drops the reply, is an ERROR once a minute with no text, and the writer goes on`() =
        writeTest {
            val writes = writes()
            codec.broken = true
            repeat(3) { writes.offer("$it") }
            runCurrent()

            val line = log.list.single()
            assertEquals(
                "ERROR Replies not cached because of a bug: cause=java.lang.IllegalStateException replies=1",
                "${line.level} ${line.formattedMessage}",
            )
            assertTrue(line.throwableProxy == null)
            advanceTimeBy(1.minutes)
            writes.offer("again")
            runCurrent()
            assertEquals(2, log.list.size)

            codec.broken = false
            writes.offer("well")
            runCurrent()
            assertEquals(1, writes.stats().stored)
            assertEquals(4, writes.dropped(ReplyDrop.FAILED))
            writes.assertBalanced(offered = 5)
        }

    private companion object {
        const val MAX_ENTRY = 1_000
        val HOUR = CacheTtl(3600)
    }
}
