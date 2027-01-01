package app.kreate.android.utils

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

    /** A keep-alive HTTP server which answers every request with its [name], or as [blocked] tells it to. */
    private class NamedServer(private val name: String) : AutoCloseable {

        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

        val entry = ProxyEntry(host = "127.0.0.1", port = server.localPort)
        val url = "http://127.0.0.1:${server.localPort}/"
        val connections = AtomicInteger()
        val requests = AtomicInteger()

        /** Status and content type of an error answer, `null` answers 200 */
        @Volatile
        var blocked: Pair<Int, String>? = null

        /** Hang up instead of answering */
        @Volatile
        var dropping = false

        @Volatile
        var lastBody = ""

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
                var length = 0
                while (true) {
                    val header = input.readLine()
                    if (header.isNullOrEmpty()) break
                    if (header.startsWith("Content-Length:", true))
                        length = header.substringAfter(':').trim().toInt()
                }
                // Test bodies are ASCII, so chars are bytes
                lastBody = String(CharArray(length) { input.read().toChar() })
                if (dropping) break
                requests.incrementAndGet()

                val (code, type) = blocked ?: (200 to "text/plain")
                it.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Type: $type\r\nContent-Length: ${name.length}\r\n\r\n$name".toByteArray())
                it.getOutputStream().flush()
            }
        }

        override fun close() = server.close()
    }

    private val origin = NamedServer("origin")
    private val first = NamedServer("first")
    private val second = NamedServer("second")

    private var current: ProxyEntry? = null
    private var configured = listOf(first.entry, second.entry)
    private var now = 0L
    private val client = OkHttpClient.Builder()
        .addInterceptor(ProxyRouting({ current }, {}, { configured }, { now }))
        .build()

    private val sorry = 403 to "text/html; charset=UTF-8"
    private val searchUrl = "http://music.invalid/youtubei/v1/search"

    private fun post(url: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(url).post("query".toRequestBody()).build())
            .execute()
            .use { it.code to it.body.string() }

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

    @Test
    fun `a blocked search is answered by the next proxy`() {
        current = first.entry
        first.blocked = sorry

        assertEquals(200 to "second", post(searchUrl))
        assertEquals("query", second.lastBody)
    }

    @Test
    fun `a blocked proxy is not asked again for an hour`() {
        current = first.entry
        first.blocked = sorry

        post(searchUrl)
        assertEquals(200 to "second", post(searchUrl))
        assertEquals(1, first.requests.get())

        // The block is remembered for searches only, other requests keep using the active proxy
        first.blocked = null
        assertEquals("first", get("http://music.invalid/youtubei/v1/browse"))
        assertEquals(200 to "second", post(searchUrl))

        now += 60 * 60 * 1000 + 1
        assertEquals(200 to "first", post(searchUrl))
    }

    @Test
    fun `the block is returned once every proxy is blocked`() {
        current = first.entry
        first.blocked = sorry
        second.blocked = 429 to "text/html"

        assertEquals(429 to "second", post(searchUrl))
        assertEquals(1, first.requests.get())
        assertEquals(1, second.requests.get())
    }

    @Test
    fun `with every proxy blocked only the one blocked longest ago is asked`() {
        current = first.entry
        first.blocked = sorry
        second.blocked = sorry
        post(searchUrl)

        now += 1000
        assertEquals(403 to "first", post(searchUrl))
        assertEquals(2, first.requests.get())
        assertEquals(1, second.requests.get())

        now += 1000
        assertEquals(403 to "second", post(searchUrl))
        assertEquals(2, first.requests.get())
        assertEquals(2, second.requests.get())

        // A block which has passed is noticed when that proxy has its turn
        second.blocked = null
        now += 1000
        assertEquals(403 to "first", post(searchUrl))
        now += 1000
        assertEquals(200 to "second", post(searchUrl))
        assertEquals(200 to "second", post(searchUrl))
        assertEquals(3, first.requests.get())
    }

    @Test
    fun `an unreachable proxy does not keep the others from being asked`() {
        current = first.entry
        configured = listOf(first.entry, second.entry)
        first.blocked = sorry
        second.blocked = sorry
        post(searchUrl)
        now += 1000
        post(searchUrl)

        // It is the second one's turn, but it is gone
        now += 1000
        second.dropping = true
        assertEquals(403 to "first", post(searchUrl))
    }

    @Test
    fun `an unreachable proxy does not hide the block`() {
        current = first.entry
        first.blocked = sorry
        configured = listOf(first.entry, ProxyEntry(host = "127.0.0.1", port = 1))

        assertEquals(403 to "first", post(searchUrl))
    }

    @Test
    fun `an unreachable proxy is skipped`() {
        current = first.entry
        first.blocked = sorry
        configured = listOf(first.entry, ProxyEntry(host = "127.0.0.1", port = 1), second.entry)

        assertEquals(200 to "second", post(searchUrl))
    }

    @Test
    fun `a single proxy is not retried and never bypassed`() {
        current = first.entry
        configured = listOf(first.entry)
        first.blocked = sorry

        assertEquals(403 to "first", post(origin.url + "youtubei/v1/search"))
        assertEquals(1, first.requests.get())
        assertEquals(0, origin.requests.get())
    }

    @Test
    fun `a block without a proxy is returned as is`() {
        origin.blocked = sorry

        assertEquals(403 to "origin", post(origin.url + "youtubei/v1/search"))
        assertEquals(0, first.requests.get())
        assertEquals(0, second.requests.get())
    }

    @Test
    fun `other refusals are left alone`() {
        current = first.entry

        // A stream host
        first.blocked = sorry
        assertEquals(403 to "first", post("http://media.invalid/videoplayback"))

        // Stream urls only work from the IP which asked for them
        assertEquals(403 to "first", post("http://music.invalid/youtubei/v1/player"))
        assertEquals(403 to "first", post("http://music.invalid/youtubei/v1/reel/reel_item_watch"))

        // An API error
        first.blocked = 403 to "application/json"
        assertEquals(403 to "first", post(searchUrl))

        assertEquals(0, second.requests.get())
    }
}
