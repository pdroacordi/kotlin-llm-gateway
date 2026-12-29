package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger

/** A gateway over a socket, and teams made through its admin API: each test has buckets of its own. */
class LimitedTeams(
    private val port: Int,
) {
    data class Team(
        val id: String,
        val key: String,
    )

    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    fun send(
        method: String,
        path: String,
        body: String = "",
        authorization: String? = null,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
        authorization?.let { request.header("Authorization", it) }
        headers.forEach { (name, value) -> request.header(name, value) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun admin(
        method: String,
        path: String,
        body: String,
    ): JsonNode {
        val response = send(method, "/admin/v1/teams$path", body, TestKeys.ADMIN_BEARER)
        check(response.statusCode() in OK) { "admin call answered ${response.statusCode()}" }
        return mapper.readTree(response.body())
    }

    fun team(
        requests: Long? = null,
        tokens: Long? = null,
    ): Team {
        val id = admin("POST", "", """{"name":"limited-${NAMES.incrementAndGet()}"}""").get("id").stringValue()
        limit(id, requests, tokens)
        return Team(id, key(id))
    }

    fun key(team: String): String =
        admin("POST", "/$team/keys", """{"name":"key-${NAMES.incrementAndGet()}"}""").get("key").stringValue()

    fun limit(
        team: String,
        requests: Long?,
        tokens: Long?,
    ) {
        admin("PUT", "/$team/limits", """{"requests_per_minute":$requests,"tokens_per_minute":$tokens}""")
    }

    /** Turns the team's response cache on for [ttl] seconds; null: off. */
    fun cache(
        team: String,
        ttl: Int?,
    ) {
        admin("PUT", "/$team/cache", """{"ttl_seconds":$ttl}""")
    }

    fun chat(
        key: String,
        body: String = CHAT,
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpResponse<String> = send("POST", CHAT_PATH, body, "Bearer $key", headers)

    companion object {
        const val CHAT_PATH = "/v1/chat/completions"
        const val CHAT = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}]}"""
        const val STREAM = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}],"stream":true}"""
        const val EMBEDDING = """{"model":"mock-embedding","input":"Hi"}"""
        private val OK = 200..299
        private val NAMES = AtomicInteger()

        fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

        fun HttpResponse<*>.limitHeaders(): Set<String> =
            headers()
                .map()
                .keys
                .filter { it.startsWith("x-ratelimit-") }
                .toSet()
    }
}
