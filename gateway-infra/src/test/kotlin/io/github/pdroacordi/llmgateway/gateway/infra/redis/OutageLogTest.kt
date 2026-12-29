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
    private val outage =
        OutageLog(
            time,
            logger,
            OutageLog.Lines(
                down = "Rate limits not enforced: cause={} unchecked={} chargesLost={}",
                bug = "Rate limits not enforced because of a bug: cause={}",
                up = "Rate limits enforced again: unchecked={} chargesLost={}",
            ),
        )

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
        outage.callFailed(TimeoutException())
        repeat(3) { outage.callFailed(TimeoutException()) }
        outage.writeFailed(TimeoutException())
        time += 60.seconds
        outage.writeFailed(RedisException("canary"))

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
        outage.callFailed(TimeoutException())
        outage.callFailed(TimeoutException())
        repeat(5) {
            outage.answered()
            outage.callFailed(TimeoutException())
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
    fun `an outage a write reported ends with a write, not with a read`() {
        outage.writeFailed(RedisException("full"))
        repeat(3) { outage.readAnswered() }
        assertEquals(1, lines().size)

        outage.writeFailed(RedisException("full"))
        outage.answered()

        assertEquals(
            listOf(
                "WARN Rate limits not enforced: cause=RedisException unchecked=0 chargesLost=1",
                "INFO Rate limits enforced again: unchecked=0 chargesLost=1",
            ),
            lines(),
        )
    }

    @Test
    fun `an outage a read reported ends with either`() {
        outage.callFailed(TimeoutException())
        outage.readAnswered()
        time += 60.seconds
        outage.callFailed(TimeoutException())
        outage.answered()

        assertEquals(listOf("WARN", "INFO", "WARN", "INFO"), lines().map { it.substringBefore(' ') })
    }

    @Test
    fun `a failed read during an outage of writes does not let a read end it`() {
        outage.writeFailed(RedisException("full"))
        time += 60.seconds
        outage.callFailed(TimeoutException())
        outage.readAnswered()

        assertEquals(listOf("WARN", "WARN"), lines().map { it.substringBefore(' ') })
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
        outage.callFailed(TimeoutException())
        repeat(3) { outage.callFailed(IllegalStateException("canary")) }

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
