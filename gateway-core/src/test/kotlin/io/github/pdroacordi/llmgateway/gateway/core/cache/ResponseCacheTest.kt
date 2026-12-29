package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.ChatRequests.Companion.obj
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.Role
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.Team
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.RecordingTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ResponseCacheTest {
    private class MovingClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private val store = InMemoryTeamStore().also { it.seed(TestKeys.hasher()) }
    private val teams = TeamSettingsBook(store)
    private val port = InMemoryResponseCache()
    private val codec = NumberingCodec()
    private val writes = RecordingReplyWrites()
    private val clock = MovingClock(NOW)
    private val keys = CacheKeys(TestKeys.HMAC_SECRET.encodeToByteArray())
    private val cache = ResponseCache(teams, keys, port, codec, writes, clock)
    private val trace = RecordingTrace()

    private suspend fun lifetime(ttl: CacheTtl?) {
        store.setCacheTtl(TestKeys.TEAM_ID, ttl)
        teams.refresh()
    }

    private suspend fun stored() {
        port.store(keys.of(CALL), codec.encode(CachedReply(DEPLOYMENT, COMPLETION, USAGE, clock.now)), HOUR)
    }

    private suspend fun lookup(
        directives: CacheDirectives = CacheDirectives(),
        call: ChatCall = CALL,
    ): CacheLookup = cache.lookup(call, directives, trace)

    private fun pass(duration: Duration) {
        clock.now += duration.toJavaDuration()
    }

    private fun slot(ttl: CacheTtl = HOUR) = CacheSlot(keys.of(CALL), ttl, DEPLOYMENT)

    private fun finding() = trace.onlyResult().cache

    @Test
    fun `a team with the cache off is asked nothing and has no span`() =
        runTest {
            assertEquals(CacheLookup.Off, lookup())

            cache.offer(CALL, CacheLookup.Off, ANSWER)
            assertEquals(0, port.finds)
            assertTrue(trace.spans.isEmpty())
            assertTrue(writes.offered.isEmpty())
        }

    @Test
    fun `nothing stored is a miss, and its reply goes to the key it asked for`() =
        runTest {
            lifetime(HOUR)

            val lookup = lookup()
            assertEquals(CacheLookup.Miss(slot()), lookup)
            assertEquals(Stage.CacheLookup, trace.spans.single().stage)
            assertEquals(StageResult(Ending.Passed, cache = CacheFinding(CacheOutcome.MISS)), trace.onlyResult())

            cache.offer(CALL, lookup, ANSWER)
            val reply = CachedReply(DEPLOYMENT, COMPLETION, USAGE, NOW)
            assertEquals(listOf(RecordingReplyWrites.Offered(keys.of(CALL), reply, HOUR)), writes.offered)
        }

    @Test
    fun `a stored reply is a hit with its age`() =
        runTest {
            lifetime(HOUR)
            stored()
            pass(90.seconds)

            val hit = CacheLookup.Hit(CachedReply(DEPLOYMENT, COMPLETION, USAGE, NOW), 90.seconds)
            assertEquals(hit, lookup())
            assertEquals(CacheFinding(CacheOutcome.HIT, 90.seconds), finding())
            cache.offer(CALL, hit, ANSWER)
            assertTrue(writes.offered.isEmpty())
        }

    @Test
    fun `another team that sends the same request misses`() =
        runTest {
            lifetime(HOUR)
            stored()
            store.createTeam(OTHER_TEAM)
            store.setCacheTtl(OTHER_TEAM.id, HOUR)
            teams.refresh()

            assertTrue(lookup(call = CALL.copy(team = OTHER_TEAM.id)) is CacheLookup.Miss)
        }

    @Test
    fun `an entry older than max-age is a miss whose reply replaces it`() =
        runTest {
            lifetime(HOUR)
            stored()
            pass(10.seconds)
            assertTrue(lookup(CacheDirectives(maxAge = 10.seconds)) is CacheLookup.Hit)
            pass(1.milliseconds)
            trace.spans.clear()

            assertEquals(CacheLookup.Miss(slot()), lookup(CacheDirectives(maxAge = 10.seconds)))
            assertEquals(CacheFinding(CacheOutcome.EXPIRED), finding())
        }

    @Test
    fun `a shortened lifetime holds for what is already stored`() =
        runTest {
            lifetime(HOUR)
            stored()
            pass(61.seconds)
            lifetime(MINUTE)

            assertEquals(CacheLookup.Miss(slot(MINUTE)), lookup())
            assertEquals(CacheFinding(CacheOutcome.EXPIRED), finding())
            assertTrue(lookup(CacheDirectives(maxAge = 3600.seconds)) is CacheLookup.Miss)
        }

    @Test
    fun `an entry from a clock that is ahead has age zero`() =
        runTest {
            lifetime(HOUR)
            stored()
            pass(-(5.seconds))

            assertEquals(ZERO, (lookup() as CacheLookup.Hit).age)
        }

    @Test
    fun `no-cache does not ask, and stores the new reply`() =
        runTest {
            lifetime(HOUR)
            stored()

            assertEquals(CacheLookup.Bypassed(slot()), lookup(CacheDirectives(maxAge = ZERO)))

            assertEquals(0, port.finds)
            assertTrue(trace.spans.isEmpty())
        }

    @Test
    fun `no-store reads, and stores nothing`() =
        runTest {
            lifetime(HOUR)
            val miss = lookup(CacheDirectives(store = false))
            assertEquals(CacheLookup.Miss(null), miss)
            cache.offer(CALL, miss, ANSWER)
            assertTrue(writes.offered.isEmpty())

            stored()
            assertTrue(lookup(CacheDirectives(store = false)) is CacheLookup.Hit)
        }

    @Test
    fun `no-cache with no-store has no part in the cache`() =
        runTest {
            lifetime(HOUR)
            stored()

            assertEquals(CacheLookup.Bypassed(null), lookup(CacheDirectives(ZERO, store = false)))
            assertEquals(0, port.finds)
        }

    @Test
    fun `the client's lifetime is cut to the team's`() =
        runTest {
            lifetime(MINUTE)

            assertEquals(CacheLookup.Miss(slot(CacheTtl(5))), lookup(CacheDirectives(ttl = CacheTtl(5))))
            assertEquals(CacheLookup.Miss(slot(MINUTE)), lookup(CacheDirectives(ttl = HOUR)))
        }

    @Test
    fun `a web search is neither read nor stored`() =
        runTest {
            lifetime(HOUR)
            val request = CALL.request.copy(extras = obj("web_search_options" to JsonValue.Object.EMPTY))

            assertEquals(CacheLookup.Bypassed(null), lookup(call = CALL.copy(request = request)))
            assertEquals(0, port.finds)
        }

    @Test
    fun `an outage and an unreadable entry are misses whose reply is stored`() =
        runTest {
            lifetime(HOUR)
            stored()
            port.available = false
            assertEquals(CacheLookup.Miss(slot()), lookup())
            assertEquals(CacheFinding(CacheOutcome.UNAVAILABLE), finding())
            trace.spans.clear()

            port.available = true
            port.corrupt("canary".encodeToByteArray())
            assertEquals(CacheLookup.Miss(slot()), lookup())
            assertEquals(CacheFinding(CacheOutcome.CORRUPT), finding())
        }

    @Test
    fun `a lookup its caller left ends as cancelled`() =
        runTest {
            lifetime(HOUR)
            port.beforeRead = { awaitCancellation() }
            val asking = launch { lookup() }
            runCurrent()

            asking.cancel()
            asking.join()

            assertEquals(StageResult(Ending.Cancelled), trace.onlyResult())
        }

    @Test
    fun `turned off or shortened during the call, the setting then holds`() =
        runTest {
            lifetime(HOUR)
            val lookup = lookup()

            lifetime(MINUTE)
            cache.offer(CALL, lookup, ANSWER)
            assertEquals(MINUTE, writes.offered.single().ttl)
            writes.offered.clear()

            lifetime(null)
            cache.offer(CALL, lookup, ANSWER)
            assertTrue(writes.offered.isEmpty())
            assertEquals(1, cache.stats().notStored[NotStored.TURNED_OFF])
        }

    @Test
    fun `a reply of another provider or model does not take the key`() =
        runTest {
            lifetime(HOUR)
            val lookup = lookup()

            cache.offer(CALL.copy(deployment = DEPLOYMENT.copy(model = ModelName("smaller"))), lookup, ANSWER)
            cache.offer(CALL.copy(deployment = DEPLOYMENT.copy(provider = ProviderId("other"))), lookup, ANSWER)
            assertTrue(writes.offered.isEmpty())
            assertEquals(2, cache.stats().notStored[NotStored.OTHER_MODEL])

            // The same model through another deployment is the same answer, and the entry names the one that gave it.
            val second = DEPLOYMENT.copy(id = DeploymentId("second"))
            cache.offer(CALL.copy(deployment = second), lookup, ANSWER)
            assertEquals(
                second,
                writes.offered
                    .single()
                    .reply.deployment,
            )
        }

    @Test
    fun `a cut reply is not offered, and every outcome is counted`() =
        runTest {
            lifetime(HOUR)
            val lookup = lookup()
            val cut =
                COMPLETION.copy(
                    choices = COMPLETION.choices.map { it.copy(finishReason = FinishReason("length")) },
                )

            cache.offer(CALL, lookup, ANSWER.copy(completion = cut))
            assertTrue(writes.offered.isEmpty())

            stored()
            lookup()
            lookup(CacheDirectives(maxAge = ZERO))
            val stats = cache.stats()
            assertEquals(1, stats.notStored[NotStored.INCOMPLETE])
            assertEquals(1, stats.lookups[CacheOutcome.MISS])
            assertEquals(1, stats.lookups[CacheOutcome.HIT])
            assertEquals(0, stats.lookups[CacheOutcome.CORRUPT])
            assertEquals(1, stats.bypassed)
        }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-29T12:00:00Z")
        val HOUR = CacheTtl(3600)
        val MINUTE = CacheTtl(60)
        val OTHER_TEAM =
            Team(TeamId(Uuid.fromLongs(7, 7)), TestKeys.name("other"), NOW)
        val DEPLOYMENT = Deployment(DeploymentId("openai"), ProviderId("openai"), ChatRequests.MODEL)
        val CALL =
            ChatCall(
                RequestId(Uuid.fromLongs(1, 1)),
                TestKeys.TEAM_ID,
                DEPLOYMENT,
                ChatRequest(ChatRequests.MODEL, listOf(ChatMessage(Role("user"), MessageContent.Text("Hi")))),
            )
        val COMPLETION =
            ChatCompletion(
                "chatcmpl-1",
                1,
                // A dated name, as providers answer with: it is not compared with the one asked for.
                ModelName("mock-chat-2026-01-01"),
                listOf(ChatChoice(0, AssistantMessage("Hello"), FinishReason("stop"))),
            )
        val USAGE = Usage(TokenCount(14), TokenCount(2))
        val ANSWER = ProviderResult.Completed(COMPLETION, USAGE)
    }
}
