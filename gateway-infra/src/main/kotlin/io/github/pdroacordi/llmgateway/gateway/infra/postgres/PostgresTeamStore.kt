package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.error.TeamStoreFailure
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.KeyCredential
import io.github.pdroacordi.llmgateway.gateway.core.team.KeyDigest
import io.github.pdroacordi.llmgateway.gateway.core.team.NewTeamKey
import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.RevokedKey
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.Team
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamKey
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamKeyId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettings
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamStorePort
import io.r2dbc.spi.ConnectionFactory
import kotlinx.coroutines.flow.toList
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitOneOrNull
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import java.time.Instant
import kotlin.time.Duration
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid

/**
 * Every write is one statement, so no transaction exists and no read-then-write race (GW-04 section 5). `timeout`
 * covers acquire and query together, per operation.
 */
class PostgresTeamStore(
    connections: ConnectionFactory,
    timeout: Duration,
) : TeamStorePort {
    private val client = DatabaseClient.create(connections)
    private val guard = StoreGuard("Team", timeout, TeamStoreFailure.Unavailable, log)

    override suspend fun findKey(digest: KeyDigest): StoreResult<KeyCredential?> =
        guard.guarded {
            val credential =
                client
                    .sql("SELECT id, team_id, expires_at, revoked_at FROM team_keys WHERE digest = :digest")
                    .bind("digest", digest.bytes())
                    .map { row, _ ->
                        KeyCredential(
                            TeamId(row.uuid("team_id")),
                            TeamKeyId(row.uuid("id")),
                            row.instantOrNull("expires_at"),
                            row.instantOrNull("revoked_at"),
                        )
                    }.awaitOneOrNull()
            StoreResult.Ok(credential)
        }

    override suspend fun createTeam(team: Team): StoreResult<Team> =
        guard.guarded {
            val created =
                client
                    .sql(
                        """
                        INSERT INTO teams (id, name, created_at) VALUES (:id, :name, :created_at)
                        ON CONFLICT (name) DO NOTHING
                        RETURNING $TEAM_COLUMNS
                        """.trimIndent(),
                    ).bind("id", team.id.value.toJavaUuid())
                    .bind("name", team.name.value)
                    .bind("created_at", team.createdAt.stored())
                    .map { row, _ -> row.team() }
                    .awaitOneOrNull()
            if (created == null) StoreResult.Failed(TeamStoreFailure.TeamNameTaken) else StoreResult.Ok(created)
        }

    override suspend fun listTeams(page: PageRequest): StoreResult<Page<Team>> =
        guard.guarded {
            val rows =
                client
                    .sql("SELECT $TEAM_COLUMNS FROM teams WHERE id > :after ORDER BY id LIMIT :limit")
                    .bindPage(page)
                    .map { row, _ -> row.team() }
                    .flow()
                    .toList()
            StoreResult.Ok(rows.toPage(page))
        }

    override suspend fun setLimits(
        team: TeamId,
        limits: TeamLimits,
    ): StoreResult<Team> =
        change(team, "requests_per_minute = :requests, tokens_per_minute = :tokens") {
            it
                .bindOrNull("requests", limits.requests?.value)
                .bindOrNull("tokens", limits.tokens?.value)
        }

    override suspend fun setCacheTtl(
        team: TeamId,
        ttl: CacheTtl?,
    ): StoreResult<Team> = change(team, "response_cache_ttl_seconds = :ttl") { it.bindOrNull("ttl", ttl?.seconds) }

    /** [assignments] is a constant of this file. */
    private suspend fun change(
        team: TeamId,
        assignments: String,
        bind: (DatabaseClient.GenericExecuteSpec) -> DatabaseClient.GenericExecuteSpec,
    ): StoreResult<Team> =
        guard.guarded {
            val statement = client.sql("UPDATE teams SET $assignments WHERE id = :id RETURNING $TEAM_COLUMNS")
            val changed =
                bind(statement.bind("id", team.value.toJavaUuid()))
                    .map { row, _ -> row.team() }
                    .awaitOneOrNull()
            if (changed == null) StoreResult.Failed(TeamStoreFailure.TeamNotFound) else StoreResult.Ok(changed)
        }

    override suspend fun loadSettings(): StoreResult<List<TeamSettings>> =
        guard.guarded {
            val rows =
                client
                    .sql(
                        """
                        SELECT id, requests_per_minute, tokens_per_minute, response_cache_ttl_seconds FROM teams
                        WHERE requests_per_minute IS NOT NULL OR tokens_per_minute IS NOT NULL
                           OR response_cache_ttl_seconds IS NOT NULL
                        """.trimIndent(),
                    ).map { row, _ -> TeamSettings(TeamId(row.uuid("id")), row.limits(), row.cacheTtl()) }
                    .flow()
                    .toList()
            StoreResult.Ok(rows)
        }

    override suspend fun createKey(key: NewTeamKey): StoreResult<TeamKey> =
        guard.guarded {
            try {
                val created = insert(key)
                if (created == null) StoreResult.Failed(TeamStoreFailure.KeyNameTaken) else StoreResult.Ok(created)
            } catch (failure: DataIntegrityViolationException) {
                if (failure.sqlState != FOREIGN_KEY_VIOLATION) throw failure
                StoreResult.Failed(TeamStoreFailure.TeamNotFound)
            }
        }

    private suspend fun insert(new: NewTeamKey): TeamKey? {
        val key = new.key
        val statement =
            client
                .sql(
                    """
                    INSERT INTO team_keys (id, team_id, name, digest, secret_version, hint, created_at, expires_at)
                    VALUES (:id, :team_id, :name, :digest, :secret_version, :hint, :created_at, :expires_at)
                    ON CONFLICT (team_id, name) WHERE revoked_at IS NULL DO NOTHING
                    RETURNING $KEY_COLUMNS
                    """.trimIndent(),
                ).bind("id", key.id.value.toJavaUuid())
                .bind("team_id", key.team.value.toJavaUuid())
                .bind("name", key.name.value)
                .bind("digest", new.digest.bytes())
                .bind("secret_version", new.secretVersion)
                .bind("hint", key.hint)
                .bind("created_at", key.createdAt.stored())
        val expiring =
            key.expiresAt?.let { statement.bind("expires_at", it.stored()) }
                ?: statement.bindNull("expires_at", Instant::class.java)
        return expiring.map { row, _ -> row.teamKey() }.awaitOneOrNull()
    }

    override suspend fun listKeys(
        team: TeamId,
        page: PageRequest,
    ): StoreResult<Page<TeamKey>> =
        guard.guarded {
            val rows =
                client
                    .sql(
                        """
                        SELECT $KEY_COLUMNS FROM team_keys
                        WHERE team_id = :team_id AND id > :after ORDER BY id LIMIT :limit
                        """.trimIndent(),
                    ).bind("team_id", team.value.toJavaUuid())
                    .bindPage(page)
                    .map { row, _ -> row.teamKey() }
                    .flow()
                    .toList()
            if (rows.isEmpty() && !client.hasTeam(team)) {
                StoreResult.Failed(TeamStoreFailure.TeamNotFound)
            } else {
                StoreResult.Ok(rows.toPage(page))
            }
        }

    override suspend fun revokeKey(
        team: TeamId,
        key: TeamKeyId,
        at: Instant,
    ): StoreResult<RevokedKey> =
        guard.guarded {
            val revoked =
                client
                    .sql(
                        """
                        UPDATE team_keys SET revoked_at = COALESCE(revoked_at, :at)
                        WHERE id = :id AND team_id = :team_id
                        RETURNING $KEY_COLUMNS, digest
                        """.trimIndent(),
                    ).bind("at", at.stored())
                    .bind("id", key.value.toJavaUuid())
                    .bind("team_id", team.value.toJavaUuid())
                    .map { row, _ -> RevokedKey(row.teamKey(), row.digest()) }
                    .awaitOneOrNull()
            if (revoked == null) StoreResult.Failed(TeamStoreFailure.KeyNotFound) else StoreResult.Ok(revoked)
        }

    private companion object {
        const val TEAM_COLUMNS =
            "id, name, created_at, requests_per_minute, tokens_per_minute, response_cache_ttl_seconds"
        const val KEY_COLUMNS = "id, team_id, name, hint, created_at, expires_at, revoked_at"
        const val FOREIGN_KEY_VIOLATION = "23503"
        val log: Logger = LoggerFactory.getLogger(PostgresTeamStore::class.java)
    }
}

private suspend fun DatabaseClient.hasTeam(team: TeamId): Boolean =
    sql("SELECT 1 AS found FROM teams WHERE id = :id")
        .bind("id", team.value.toJavaUuid())
        .map { row, _ -> row.get("found") }
        .awaitSingleOrNull() != null
