package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys.TEAM_ID
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class TeamRateLimiterTest {
    private val store = InMemoryTeamStore().also { it.seed(TestKeys.hasher()) }
    private val book = TeamSettingsBook(store)
    private val port = InMemoryRateLimiter(TestTimeSource())
    private val undefaulted = TeamRateLimiter(book, port)
    private val defaulted = TeamRateLimiter(book, port, TeamLimits(RequestsPerMinute(3), TokensPerMinute(30)))

    private suspend fun stored(limits: TeamLimits) {
        store.setLimits(TEAM_ID, limits)
        book.refresh()
    }

    private suspend fun TeamRateLimiter.limits(team: TeamId): Pair<Long?, Long?> {
        val admitted = admit(team) as Admission.Admitted
        return admitted.requests?.limit to admitted.tokens?.limit
    }

    @Test
    fun `a stored limit wins over its default, each kind by itself`() =
        runTest {
            stored(TeamLimits(RequestsPerMinute(7), null))

            assertEquals(7L to null, undefaulted.limits(TEAM_ID))
            assertEquals(7L to 30L, defaulted.limits(TEAM_ID))
        }

    @Test
    fun `a team with no limit asks the port nothing`() =
        runTest {
            assertEquals(Admission.Unlimited, undefaulted.admit(TEAM_ID))
            assertTrue(undefaulted.charge(TEAM_ID, TokenCount(5)))

            assertEquals(0, port.admissions)
            assertTrue(port.charges.isEmpty())
        }

    @Test
    fun `the defaults hold before the first snapshot and for an unknown team`() =
        runTest {
            assertEquals(3L to 30L, defaulted.limits(TEAM_ID))
            book.refresh()

            assertEquals(3L to 30L, defaulted.limits(TeamId(Uuid.fromLongs(9, 9))))
        }

    @Test
    fun `a team is limited by its own limits or by the defaults`() =
        runTest {
            assertFalse(undefaulted.isLimited(TEAM_ID))
            assertTrue(defaulted.isLimited(TEAM_ID))

            stored(TeamLimits(RequestsPerMinute(7), null))

            assertTrue(undefaulted.isLimited(TEAM_ID))
        }

    @Test
    fun `only a team with a token limit is charged`() =
        runTest {
            stored(TeamLimits(RequestsPerMinute(7), null))
            assertFalse(undefaulted.hasTokenLimit(TEAM_ID))
            assertTrue(undefaulted.charge(TEAM_ID, TokenCount(5)))
            assertTrue(port.charges.isEmpty())

            assertTrue(defaulted.hasTokenLimit(TEAM_ID))
            assertTrue(defaulted.charge(TEAM_ID, TokenCount(5)))

            assertEquals(listOf(InMemoryRateLimiter.Charge(TEAM_ID, 5)), port.charges)
        }

    @Test
    fun `an outage is unchecked and the charge is not applied`() =
        runTest {
            port.available = false

            assertEquals(Admission.Unchecked, defaulted.admit(TEAM_ID))
            assertFalse(defaulted.charge(TEAM_ID, TokenCount(5)))
        }
}
