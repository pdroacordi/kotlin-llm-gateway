package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamStorePort
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.time.toKotlinDuration

/** The snapshot of the teams' settings, which the hot path reads without suspending (ADR-RL-01-006). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TeamSettingsProperties::class)
class TeamSettingsConfiguration {
    @Bean
    fun teamSettingsBook(store: TeamStorePort): TeamSettingsBook = TeamSettingsBook(store)

    @Bean
    fun teamSettingsRefresher(
        book: TeamSettingsBook,
        properties: TeamSettingsProperties,
    ): SnapshotRefresher {
        properties.validate()
        return SnapshotRefresher(
            Snapshot("Team settings", "changed settings", book::refresh),
            properties.refreshInterval.toKotlinDuration(),
            properties.startupTimeout.toKotlinDuration(),
        )
    }
}
