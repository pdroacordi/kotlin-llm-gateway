package io.github.pdroacordi.llmgateway.gateway.infra.redis

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A TCP proxy on loopback that can cut a connection after a request reached the server and before its reply leaves. */
internal class CuttingProxy(
    private val host: String,
    private val port: Int,
    localPort: Int = 0,
) : AutoCloseable {
    private val server = ServerSocket(localPort, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val silent = CopyOnWriteArraySet<Socket>()
    private val accepted = AtomicInteger()

    /** The next reply is dropped and its connection closed. */
    @Volatile
    var cutNextReply = false

    @Volatile
    var repliesCut = 0
        private set

    /** Held back before each reply is passed on, in ms. */
    @Volatile
    var replyDelay = 0L

    val connections: Int get() = accepted.get()
    val uri: String get() = "redis://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            untilClosed {
                while (true) {
                    val client = server.accept()
                    val upstream = Socket(host, port)
                    sockets += listOf(client, upstream)
                    accepted.incrementAndGet()
                    thread(isDaemon = true) { untilClosed { pump(client, upstream) } }
                    thread(isDaemon = true) { untilClosed { pump(upstream, client, isReply = true) } }
                }
            }
        }
    }

    /** The connections of now stay open and pass nothing on, as if the host had vanished; a new one works. */
    fun swallow() {
        silent += sockets
    }

    private fun pump(
        from: Socket,
        to: Socket,
        isReply: Boolean = false,
    ) {
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val count = from.getInputStream().read(buffer)
                if (count < 0) return
                if (from in silent) continue
                if (isReply) Thread.sleep(replyDelay)
                if (isReply && cutNextReply) {
                    cutNextReply = false
                    repliesCut += 1
                    return
                }
                to.getOutputStream().write(buffer, 0, count)
            }
        } finally {
            from.close()
            to.close()
        }
    }

    private fun untilClosed(work: () -> Unit) {
        try {
            work()
        } catch (_: IOException) {
            return
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { it.close() }
    }
}
