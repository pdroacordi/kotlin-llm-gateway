package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import java.time.Clock

/** A [ResponseCache] on the fakes, off for [TestKeys.TEAM_ID] until [lifetime] says otherwise. */
class TestResponseCache(
    clock: Clock = Clock.systemUTC(),
) {
    private val teams = InMemoryTeamStore().also { it.seed(TestKeys.hasher()) }
    private val settings = TeamSettingsBook(teams)

    val port = InMemoryResponseCache()
    val codec = NumberingCodec()
    val writes = RecordingReplyWrites()
    val keys = CacheKeys(TestKeys.HMAC_SECRET.encodeToByteArray())
    val cache = ResponseCache(settings, keys, port, codec, writes, clock)

    suspend fun lifetime(ttl: CacheTtl?) {
        teams.setCacheTtl(TestKeys.TEAM_ID, ttl)
        settings.refresh()
    }

    /** Stores what has been offered, as the writer would. */
    suspend fun writeOffered() {
        writes.offered.forEach { port.store(it.key, codec.encode(it.reply), it.ttl) }
        writes.offered.clear()
    }
}

/** Keeps each reply in memory and gives its number as the bytes: the real codec is the app's. */
class NumberingCodec : CachedReplyCodec {
    private val replies = mutableListOf<CachedReply>()

    override fun encode(reply: CachedReply): ByteArray {
        replies += reply
        return (replies.size - 1).toString().encodeToByteArray()
    }

    override fun decode(bytes: ByteArray): CachedReply? = bytes.decodeToString().toIntOrNull()?.let(replies::getOrNull)
}
