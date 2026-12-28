package io.github.pdroacordi.llmgateway.gateway.app.trace

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Keeps the bytes an exporter POSTs, where a leak would leave the process (ADR-OBS-01-007). */
class OtlpReceiver : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val posts = CopyOnWriteArrayList<ByteArray>()

    val endpoint: String get() = "http://127.0.0.1:${server.address.port}/v1/traces"

    init {
        server.createContext("/v1/traces") { exchange ->
            posts += exchange.requestBody.readAllBytes()
            exchange.sendResponseHeaders(OK, NO_BODY)
            exchange.close()
        }
        server.start()
    }

    /** One character per byte, so every ASCII string of the uncompressed protobuf can be searched. */
    fun text(): String = posts.joinToString("\n") { it.toString(Charsets.ISO_8859_1) }

    /** Waits for [text], such as a request ID: an export that never happened then cannot pass for one with no leak. */
    fun awaitText(text: String) {
        val deadline = TimeSource.Monotonic.markNow() + WAIT
        while (text !in text()) {
            check(deadline.hasNotPassedNow()) { "$text was not exported within $WAIT" }
            Thread.sleep(POLL_MS)
        }
    }

    override fun close() = server.stop(0)

    private companion object {
        const val OK = 200
        const val NO_BODY = -1L
        const val POLL_MS = 25L
        val WAIT = 10.seconds
    }
}
