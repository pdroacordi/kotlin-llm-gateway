package io.github.pdroacordi.llmgateway.gateway.app.config

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.web.server.context.WebServerInitializedEvent
import org.springframework.context.ApplicationListener
import kotlin.time.Duration.Companion.seconds

/** What `PriceCatalogRefresherTest` does not show: the lines name the snapshot, and the app has one for settings. */
@OptIn(ExperimentalCoroutinesApi::class)
class SnapshotRefresherTest {
    private val logger = LoggerFactory.getLogger(SnapshotRefresher::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun listen() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun stop() {
        logger.detachAppender(appender)
    }

    @Test
    fun `each line names its snapshot and what can be missing`() =
        runTest {
            var answer: () -> Boolean = { false }
            val refresher =
                SnapshotRefresher(
                    Snapshot("Team settings", "changed settings") { answer() },
                    30.seconds,
                    10.seconds,
                    StandardTestDispatcher(testScheduler),
                )
            try {
                refresher.loadFirst()
                refresher.start()
                answer = { true }
                advanceTimeBy(31.seconds)
                answer = { error("a row that cannot be mapped") }
                advanceTimeBy(30.seconds)
            } finally {
                refresher.destroy()
            }

            assertEquals(
                listOf(
                    "Team settings not refreshed: changed settings can be missing until it recovers",
                    "Team settings refreshed again",
                    "Team settings refresh failed; the last one stays",
                ),
                appender.list.map { it.formattedMessage },
            )
        }

    @Test
    fun `stored limits hold when the server begins taking requests`() {
        val limits = TeamLimits(RequestsPerMinute(7), null)
        val seen = mutableListOf<TeamLimits>()
        val listener =
            ApplicationListener<WebServerInitializedEvent> { event ->
                seen += event.applicationContext.getBean(TeamSettingsBook::class.java).limits(TestKeys.TEAM_ID)
            }

        isolatedGateway()
            .initializers({ context ->
                context.beanFactory.addBeanPostProcessor(LimitsBefore(limits))
            })
            .listeners(listener)
            .run("--server.port=0")
            .close()

        assertEquals(listOf(limits), seen)
    }

    private class LimitsBefore(
        private val limits: TeamLimits,
    ) : BeanPostProcessor {
        override fun postProcessAfterInitialization(
            bean: Any,
            beanName: String,
        ): Any {
            if (bean is InMemoryTeamStore) runBlocking { bean.setLimits(TestKeys.TEAM_ID, limits) }
            return bean
        }
    }
}
