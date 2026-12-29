package io.github.pdroacordi.llmgateway.gateway.infra.redis

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class OutageLogTest {
    private val time = TestTimeSource()
    private val logger = LoggerFactory.getLogger(OutageLogTest::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private val outage = OutageLog(time, logger)

    @BeforeEach
    fun listen() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun stop() {
        logger.detachAppender(appender)
    }

    private fun lines(): List<String> = appender.list.map { "${it.level} ${it.formattedMessage}" }

    @Test
    fun `an outage is one WARN a minute, each with what was lost since the last line`() {
        outage.admissionFailed(TimeoutException())
        repeat(3) { outage.admissionFailed(TimeoutException()) }
        outage.chargeFailed(TimeoutException())
        time += 60.seconds
        outage.chargeFailed(RedisException("canary"))

        assertEquals(
            listOf(
                "WARN Rate limits not enforced: cause=TimeoutException unchecked=1 chargesLost=0",
                "WARN Rate limits not enforced: cause=RedisException unchecked=3 chargesLost=2",
            ),
            lines(),
        )
    }

    @Test
    fun `a success ends an outage with one INFO and does not reset the minute`() {
        outage.answered()
        outage.admissionFailed(TimeoutException())
        outage.admissionFailed(TimeoutException())
        repeat(5) {
            outage.answered()
            outage.admissionFailed(TimeoutException())
        }

        assertEquals(
            listOf(
                "WARN Rate limits not enforced: cause=TimeoutException unchecked=1 chargesLost=0",
                "INFO Rate limits enforced again: unchecked=1 chargesLost=0",
            ),
            lines(),
        )
    }

    @Test
    fun `a warm-up that keeps failing is said once`() {
        repeat(3) {
            outage.warmUpFailed(RedisException("canary"))
            time += 60.seconds
        }

        assertEquals(listOf("WARN Rate limits not enforced: cause=RedisException unchecked=0 chargesLost=0"), lines())
    }

    @Test
    fun `a bug is an ERROR of its own, once a minute`() {
        outage.admissionFailed(TimeoutException())
        repeat(3) { outage.admissionFailed(IllegalStateException("canary")) }

        assertEquals("ERROR Rate limits not enforced because of a bug: cause=IllegalStateException", lines().last())
        assertEquals(2, lines().size)
    }

    @ParameterizedTest
    @CsvSource(
        "ERR user_script:3: attempt to index a nil value, BUG",
        "WRONGTYPE Operation against a key holding the wrong kind of value, BUG",
        "OOM command not allowed when used memory > 'maxmemory', REFUSED",
        "LOADING Redis is loading the dataset in memory, REFUSED",
        "NOAUTH Authentication required., REFUSED",
    )
    fun `an error reply is told by its code`(
        message: String,
        expected: FailureCause,
    ) {
        assertEquals(expected, FailureCause.of(RedisCommandExecutionException(message)))
    }

    @Test
    fun `what is not an answer of Redis`() {
        assertEquals(FailureCause.TIMEOUT, FailureCause.of(TimeoutException()))
        listOf(RedisException("closed"), IOException(), CancellationException()).forEach {
            assertEquals(FailureCause.UNREACHABLE, FailureCause.of(it))
        }
        assertEquals(FailureCause.BUG, FailureCause.of(IllegalStateException()))
    }
}
