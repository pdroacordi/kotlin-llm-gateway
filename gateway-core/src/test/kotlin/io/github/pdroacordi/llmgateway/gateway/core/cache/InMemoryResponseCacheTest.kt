package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.error.ResponseCacheUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.TestTimeSource

class InMemoryResponseCacheTest : ResponseCacheContract() {
    private val time = TestTimeSource()
    private val fake = InMemoryResponseCache(time)

    override fun cache(): ResponseCachePort = fake

    override suspend fun advance(duration: Duration) {
        time += duration
    }

    @Test
    fun `an outage finds nothing, stores nothing and deletes nothing`() =
        runTest {
            fake.store(key(team, "a"), ONE, HOUR)
            fake.available = false

            assertEquals(CacheRead.Unavailable, fake.find(key(team, "a")))
            assertFalse(fake.store(key(team, "b"), ONE, HOUR))
            assertEquals(StoreResult.Failed(ResponseCacheUnavailable), fake.deleteAll(team))

            fake.available = true
            assertEquals(CacheRead.Absent, fake.find(key(team, "b")))
            assertEquals(1, fake.keys.size)
        }
}
