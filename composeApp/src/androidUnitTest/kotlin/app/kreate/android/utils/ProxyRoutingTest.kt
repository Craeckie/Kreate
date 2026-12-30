package app.kreate.android.utils

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProxyRoutingTest {

    /** A keep-alive HTTP server which answers every request with its [name]. */
    private class NamedServer(private val name: String) : AutoCloseable {

        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

        val entry = ProxyEntry(host = "127.0.0.1", port = server.localPort)
        val url = "http://127.0.0.1:${server.localPort}/"
        val connections = AtomicInteger()

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    connections.incrementAndGet()
                    thread(isDaemon = true) { runCatching { serve(socket) } }
                }
            }
        }

        private fun serve(socket: Socket) = socket.use {
            val input = it.getInputStream().bufferedReader()
            while (input.readLine() != null) {
                while (!input.readLine().isNullOrEmpty()) Unit

                it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${name.length}\r\n\r\n$name".toByteArray())
                it.getOutputStream().flush()
            }
        }

        override fun close() = server.close()
    }

    private val origin = NamedServer("origin")
    private val first = NamedServer("first")
    private val second = NamedServer("second")

    private var current: ProxyEntry? = null
    private val client = OkHttpClient.Builder()
        .addInterceptor(ProxyRouting({ current }, {}))
        .build()

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url).build())
            .execute()
            .use { it.body.string() }

    @After
    fun tearDown() {
        listOf(origin, first, second).forEach(NamedServer::close)
    }

    @Test
    fun `a switch is not defeated by a pooled connection through the old proxy`() {
        val url = "http://music.invalid/"

        current = first.entry
        assertEquals("first", get(url))
        assertEquals("first", get(url))

        current = second.entry
        assertEquals("second", get(url))

        current = first.entry
        assertEquals("first", get(url))

        // Connections are still reused, one per proxy
        assertEquals(1, first.connections.get())
        assertEquals(1, second.connections.get())
    }

    @Test
    fun `a pooled direct connection is not reused once a proxy is enabled`() {
        assertEquals("origin", get(origin.url))

        current = first.entry
        assertEquals("first", get(origin.url))
    }
}
