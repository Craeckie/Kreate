package app.kreate.android.utils

import co.touchlab.kermit.Logger
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Application interceptor that pins every call to the proxy which is [current] when it starts.
 *
 * Each proxy (and the direct connection) gets its **own [ProxySelector] object**. OkHttp reuses a
 * pooled connection when the target and the selector object match, without looking at which proxy
 * the selector picked, so one shared selector would keep sending requests through the old proxy
 * after a switch, over idle and busy (HTTP/2) connections alike.
 *
 * YouTube can block single API endpoints (search) for an exit IP which otherwise works fine. Such a
 * call is sent again through the next of the [configured] proxies, while [current] stays as it is.
 * With all of them known to be blocked, a call only asks the one whose block is the oldest.
 *
 * That takes a new call: OkHttp keeps a call on its first connection as long as host and port match,
 * so a second `proceed` would go out through the same proxy again, whatever its selector says.
 */
internal class ProxyRouting(
    private val current: () -> ProxyEntry?,
    private val onConnectFailed: (URI?) -> Unit,
    private val configured: () -> List<ProxyEntry> = { emptyList() },
    private val now: () -> Long = System::currentTimeMillis
) : Interceptor {

    private inner class Fixed(private val entry: ProxyEntry?) : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(entry?.toProxy() ?: Proxy.NO_PROXY)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) =
            onConnectFailed(uri)
    }

    private val direct = Fixed(null)

    private val perProxy = ConcurrentHashMap<ProxyEntry, Fixed>()

    private fun selectorFor(entry: ProxyEntry?): ProxySelector =
        if (entry == null) direct else perProxy.getOrPut(entry) { Fixed(entry) }

    /** When each proxy's block of an API path is forgotten */
    private val blockedUntil = ConcurrentHashMap<Pair<String, ProxyEntry>, Long>()

    private fun isBlocked(path: String, entry: ProxyEntry): Boolean =
        now() < (blockedUntil[path to entry] ?: Long.MIN_VALUE)

    /** The proxy for a call copy, which runs through this interceptor again on the same thread */
    private val pinned = ThreadLocal<ProxyEntry>()

    private fun send(chain: Interceptor.Chain, entry: ProxyEntry?): Response =
        chain.withProxySelector(selectorFor(entry)).proceed(chain.request())

    private fun sendCopy(chain: Interceptor.Chain, entry: ProxyEntry): Response {
        // Cancelling the original doesn't reach its copies
        if (chain.call().isCanceled()) throw IOException("Canceled")

        pinned.set(entry)
        return try {
            chain.call().clone().execute()
        } finally {
            pinned.remove()
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        pinned.get()?.let { entry ->
            pinned.remove()
            return send(chain, entry)
        }

        val request = chain.request()
        val path = request.url.encodedPath
        val active = current()

        return if (active == null || !mayChangeExit(path) || request.body?.isOneShot() == true)
            send(chain, active)
        else
            sendPastBlocks(chain, path, active)
    }

    /** Stream urls only work from the IP which asked for them, so those endpoints stay put. */
    private fun mayChangeExit(path: String): Boolean =
        path.startsWith("/youtubei/")
            && !path.startsWith("/youtubei/v1/player")
            && !path.startsWith("/youtubei/v1/reel/")

    /**
     * Try [active] and the proxies after it, the ones known to be blocked last. If all of them
     * are, trying each would only take time: ask one, the one blocked longest ago.
     */
    private fun sendPastBlocks(chain: Interceptor.Chain, path: String, active: ProxyEntry): Response {
        val all = configured()
        val start = all.indexOf(active).coerceAtLeast(0)
        val rotation = (listOf(active) + all.drop(start) + all.take(start)).distinct()
        val allBlocked = rotation.all { isBlocked(path, it) }
        val candidates =
            if (allBlocked) rotation.sortedBy { blockedUntil[path to it] }
            else rotation.sortedBy { isBlocked(path, it) }

        var blocked: Response? = null
        var failure: IOException? = null
        for ((attempt, entry) in candidates.withIndex()) {
            val response = try {
                if (attempt == 0) send(chain, entry) else sendCopy(chain, entry)
            } catch (e: IOException) {
                // An unreachable active proxy is the health check's business
                if (chain.call().isCanceled() || (!allBlocked && entry == active && blocked == null)) throw e
                // It had its turn, the next call starts with another one
                if (allBlocked) blockedUntil[path to entry] = now() + BLOCK_MEMORY_MS
                failure = e
                continue
            }

            if (!response.isBlockPage()) {
                blockedUntil.remove(path to entry)
                return response
            }

            Logger.i(TAG) { "HTTP ${response.code} block page for $path through proxy ${all.indexOf(entry)}" }
            blockedUntil[path to entry] = now() + BLOCK_MEMORY_MS
            // The next attempt requires this response to be closed, so keep a copy
            blocked = response.use { it.newBuilder().body(it.peekBody(MAX_BLOCK_PAGE_BYTES)).build() }
            if (allBlocked) break
        }

        return blocked ?: throw checkNotNull(failure)
    }

    /** Google's "automated queries" page. API errors are JSON. */
    private fun Response.isBlockPage(): Boolean =
        (code == 403 || code == 429) && header("Content-Type")?.startsWith("text/html") == true

    private companion object {
        const val TAG = "ProxyRouting"
        const val BLOCK_MEMORY_MS = 60 * 60 * 1000L
        const val MAX_BLOCK_PAGE_BYTES = 64 * 1024L
    }
}
