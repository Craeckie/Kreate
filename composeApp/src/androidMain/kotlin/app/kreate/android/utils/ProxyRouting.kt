package app.kreate.android.utils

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
 */
internal class ProxyRouting(
    private val current: () -> ProxyEntry?,
    private val onConnectFailed: (URI?) -> Unit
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

    override fun intercept(chain: Interceptor.Chain): Response =
        chain.withProxySelector(selectorFor(current())).proceed(chain.request())
}
