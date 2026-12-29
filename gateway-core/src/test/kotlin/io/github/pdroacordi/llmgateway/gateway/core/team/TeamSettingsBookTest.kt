package io.github.pdroacordi.llmgateway.gateway.core.team

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys.TEAM_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class TeamSettingsBookTest {
    private val store = InMemoryTeamStore().also { it.seed(TestKeys.hasher()) }
    private val book = TeamSettingsBook(store)

    @Test
    fun `no team has a limit before the first load, nor one the store does not name`() =
        runTest {
            store.setLimits(TEAM_ID, LIMITS)
            assertEquals(TeamLimits.NONE, book.limits(TEAM_ID))

            assertTrue(book.refresh())

            assertEquals(LIMITS, book.limits(TEAM_ID))
            assertEquals(TeamLimits.NONE, book.limits(TeamId(Uuid.fromLongs(9, 9))))
        }

    @Test
    fun `a cache lifetime holds from the refresh that reads it to the one that finds it gone`() =
        runTest {
            store.setCacheTtl(TEAM_ID, CacheTtl(60))
            assertNull(book.cacheTtl(TEAM_ID))

            book.refresh()
            assertEquals(CacheTtl(60), book.cacheTtl(TEAM_ID))
            assertNull(book.cacheTtl(TeamId(Uuid.fromLongs(9, 9))))

            store.setCacheTtl(TEAM_ID, null)
            book.refresh()
            assertNull(book.cacheTtl(TEAM_ID))
        }

    @Test
    fun `an outage keeps the last settings`() =
        runTest {
            store.setLimits(TEAM_ID, LIMITS)
            book.refresh()
            store.available = false

            assertFalse(book.refresh())

            assertEquals(LIMITS, book.limits(TEAM_ID))
        }

    @Test
    fun `a limit taken away is gone after a refresh`() =
        runTest {
            store.setLimits(TEAM_ID, LIMITS)
            book.refresh()
            store.setLimits(TEAM_ID, TeamLimits.NONE)

            book.refresh()

            assertEquals(TeamLimits.NONE, book.limits(TEAM_ID))
        }

    @Test
    fun `a slow load that began before a write does not overwrite the load that followed it`() =
        runTest {
            val firstLoad = CompletableDeferred<Unit>()
            val slowAtFirst =
                object : TeamStorePort by store {
                    private var loads = 0

                    override suspend fun loadSettings(): StoreResult<List<TeamSettings>> {
                        loads += 1
                        val rows = store.loadSettings()
                        if (loads == 1) firstLoad.await()
                        return rows
                    }
                }
            val book = TeamSettingsBook(slowAtFirst)
            val periodic = launch { book.refresh() }
            runCurrent()
            store.setLimits(TEAM_ID, LIMITS)
            val afterWrite = launch { book.refresh() }
            runCurrent()

            firstLoad.complete(Unit)
            periodic.join()
            afterWrite.join()

            assertEquals(LIMITS, book.limits(TEAM_ID))
        }

    private companion object {
        val LIMITS = TeamLimits(RequestsPerMinute(7), null)
    }
}
