package io.github.pdroacordi.llmgateway.gateway.core.team

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The settings in use, of the teams that have any. A failed refresh keeps the last ones, however old, and reading
 * never suspends (ADR-RL-01-006).
 */
class TeamSettingsBook(
    private val store: TeamStorePort,
) {
    @Volatile
    private var settings: Map<TeamId, TeamSettings> = emptyMap()

    // A load that began before a write must not publish after the load that followed it.
    private val oneAtATime = Mutex()

    /** What is stored, without the gateway's defaults. */
    fun limits(team: TeamId): TeamLimits = settings[team]?.limits ?: TeamLimits.NONE

    /** Null: the response cache is off for the team. */
    fun cacheTtl(team: TeamId): CacheTtl? = settings[team]?.cacheTtl

    /** False on an outage. */
    suspend fun refresh(): Boolean =
        oneAtATime.withLock {
            when (val rows = store.loadSettings()) {
                is StoreResult.Ok -> {
                    settings = rows.value.associateBy { it.team }
                    true
                }

                is StoreResult.Failed -> {
                    false
                }
            }
        }
}
