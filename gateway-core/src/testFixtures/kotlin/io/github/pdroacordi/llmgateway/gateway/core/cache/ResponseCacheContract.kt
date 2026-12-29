package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** What both adapters of [ResponseCachePort] do. Every test has teams of its own, so one store serves them all. */
abstract class ResponseCacheContract {
    protected abstract fun cache(): ResponseCachePort

    /** Lets time pass for the store: real time for a real one. */
    protected abstract suspend fun advance(duration: Duration)

    protected val team = TeamId(Uuid.random())
    protected val other = TeamId(Uuid.random())

    protected fun key(
        team: TeamId,
        name: String,
    ): CacheKey {
        val digest = MessageDigest.getInstance("SHA-256").digest(name.encodeToByteArray())
        return CacheKey(team, HexFormat.of().formatHex(digest))
    }

    protected fun CacheRead.bytes(): ByteArray = (this as CacheRead.Found).bytes

    @Test
    fun `what is stored is found, byte for byte`() =
        runBlocking {
            val bytes = ByteArray(256) { it.toByte() }

            assertTrue(cache().store(key(team, "a"), bytes, HOUR))

            assertArrayEquals(bytes, cache().find(key(team, "a")).bytes())
            assertEquals(CacheRead.Absent, cache().find(key(team, "b")))
        }

    @Test
    fun `another team's key finds nothing, though the digest is the same`() =
        runBlocking {
            cache().store(key(team, "a"), ONE, HOUR)

            assertEquals(CacheRead.Absent, cache().find(key(other, "a")))
        }

    @Test
    fun `a second store replaces the entry and its lifetime`() =
        runBlocking {
            cache().store(key(team, "a"), ONE, CacheTtl(1))
            cache().store(key(team, "a"), TWO, HOUR)
            advance(1100.milliseconds)

            assertArrayEquals(TWO, cache().find(key(team, "a")).bytes())
        }

    @Test
    fun `an entry is gone after its lifetime, and a read does not extend it`() =
        runBlocking {
            cache().store(key(team, "a"), ONE, CacheTtl(1))
            advance(500.milliseconds)
            assertArrayEquals(ONE, cache().find(key(team, "a")).bytes())

            advance(600.milliseconds)

            assertEquals(CacheRead.Absent, cache().find(key(team, "a")))
        }

    @Test
    fun `deleteAll counts what it deletes and spares other teams`() =
        runBlocking {
            repeat(3) { cache().store(key(team, "$it"), ONE, HOUR) }
            cache().store(key(other, "0"), ONE, HOUR)

            assertEquals(StoreResult.Ok(3L), cache().deleteAll(team))

            assertEquals(CacheRead.Absent, cache().find(key(team, "0")))
            assertArrayEquals(ONE, cache().find(key(other, "0")).bytes())
            assertEquals(StoreResult.Ok(0L), cache().deleteAll(team))
        }

    protected companion object {
        val HOUR = CacheTtl(3600)
        val ONE = "one".encodeToByteArray()
        val TWO = "two".encodeToByteArray()
    }
}
