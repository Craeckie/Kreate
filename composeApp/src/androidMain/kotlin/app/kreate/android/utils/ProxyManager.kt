package app.kreate.android.utils

import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import app.kreate.android.Preferences
import app.kreate.android.R
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import me.knighthat.utils.Toaster
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "ProxyManager"

object ProxyManager {

    private val checking = AtomicBoolean(false)

    /**
     * The sticky pointer routing reads. Proxy switches happen on OkHttp and player threads, where
     * [Preferences] silently drops writes, so this changes at once and the preference follows.
     */
    private val active = AtomicInteger(0)

    /** Reachability test used by the health check, replaced in tests. */
    internal var healthProbe: (Proxy) -> Boolean = ::probe

    /** The most recently started health check. */
    internal var lastCheck: Job? = null
        private set

    private val json = Json { ignoreUnknownKeys = true }

    /** The configured proxy list, decoded from [Preferences.PROXY_LIST]. */
    fun list(): List<ProxyEntry> =
        runCatching { json.decodeFromString<List<ProxyEntry>>(Preferences.PROXY_LIST.value) }
            .getOrDefault(emptyList())

    /** Replace the configured proxy list, clamping the active index if it shrank out of bounds. */
    fun setList(entries: List<ProxyEntry>) {
        Preferences.PROXY_LIST.value = json.encodeToString(entries)
        if (activeIndex() >= entries.size)
            setActiveIndex(0)
    }

    fun activeIndex(): Int = active.get()

    private fun setActiveIndex(index: Int) {
        active.set(index)
        persistActiveIndex()
    }

    /** Write the pointer to [Preferences], which only accepts writes on the main thread. */
    private fun persistActiveIndex() {
        // Reads the pointer when it runs, so a late post can't store an outdated value
        val write = Runnable { Preferences.PROXY_ACTIVE_INDEX.value = active.get() }

        if (Looper.myLooper() == Looper.getMainLooper())
            write.run()
        else
            Handler(Looper.getMainLooper()).post(write)
    }

    /** Take over the persisted pointer. */
    internal fun loadActiveIndex() = active.set(Preferences.PROXY_ACTIVE_INDEX.value)

    fun addEntry(entry: ProxyEntry) = setList(list() + entry)

    /** Remove [entry], resetting the active pointer to 0 if it was the currently active one. */
    fun removeEntry(entry: ProxyEntry) {
        val current = list()
        val wasActive = current.indexOf(entry) == activeIndex()
        setList(current - entry)
        if (wasActive) setActiveIndex(0)
    }

    private fun entryAt(index: Int): ProxyEntry? =
        if (Preferences.IS_PROXY_ENABLED.value) list().getOrNull(index) else null

    /** The current sticky proxy, or `null` when disabled or no entries are configured. */
    fun currentProxy(): Proxy? = entryAt(activeIndex())?.toProxy()

    /**
     * Advance the sticky active proxy past [from] (a no-op unless [from] still matches the
     * current active index, so concurrent failures on the same proxy collapse into a single
     * switch). Returns the resulting active index.
     */
    fun switchToNextProxy(from: Int): Int {
        val next = ProxyRotation(list(), from).next(from).activeIndex
        // Only one of several threads failing on the same proxy gets to switch
        if (next != from && active.compareAndSet(from, next)) {
            Logger.i(TAG) { "Switching active proxy: index $from -> $next" }
            persistActiveIndex()
        }
        return activeIndex()
    }

    /**
     * Routes every call of a client through the active proxy.
     *
     * Routing is **prefs-driven and fail-closed**: when the proxy is enabled, every
     * connection uses the active configured proxy — never direct. A failed connection does NOT
     * downgrade to [Proxy.NO_PROXY] so that a transient failure cannot leak a
     * direct-egress request while the proxy is enabled. An API call which is blocked on the
     * active proxy's exit is answered by another proxy, see [ProxyRouting].
     */
    val routing: Interceptor = ProxyRouting({ entryAt(activeIndex()) }, ::onConnectFailed, ::list)

    /**
     * OkHttp reports every failed connect here, cancelled calls included, so this alone never
     * switches proxies: the health check does, if the active one really is unreachable.
     */
    internal fun onConnectFailed(uri: URI?) {
        if (!Preferences.IS_PROXY_ENABLED.value) return

        Logger.w(TAG) { "Proxy connection to $uri failed — scheduling health recheck" }
        scheduleCheck()
    }

    /**
     * Start watching network availability, do an initial proxy probe, and — once, the first
     * time this runs after the multi-proxy list was introduced — migrate a legacy single
     * proxy setting into it.
     */
    fun initialize() {
        loadActiveIndex()
        migrateLegacyProxyIfNeeded()

        CoroutineScope(Dispatchers.IO).launch {
            ConnectivityUtils.isAvailable.collect { available ->
                if (available) scheduleCheck()
            }
        }
    }

    /**
     * One-shot migration from the legacy single-proxy prefs ([Preferences.PROXY_HOST] et al.)
     * into [Preferences.PROXY_LIST]. Gated on the **key being absent**, not on the list being
     * empty — checking `== "[]"` would resurrect the legacy proxy every launch after the user
     * deletes all entries, since accessing [Preferences.PROXY_LIST] itself writes the "[]"
     * default once and never after. [Preferences.PROXY_HOST] is cleared once migrated so this
     * can never fire twice.
     */
    private fun migrateLegacyProxyIfNeeded() {
        val prefs = Preferences.preferences
        if (prefs.contains(Preferences.Key.PROXY_LIST)) return

        val legacyHost = prefs.getString(Preferences.Key.PROXY_HOST, "").orEmpty()
        if (legacyHost.isBlank()) return

        val legacyScheme = prefs.getString(Preferences.Key.PROXY_SCHEME, Proxy.Type.HTTP.name)
            ?: Proxy.Type.HTTP.name
        val legacyPort = prefs.getInt(Preferences.Key.PROXY_PORT, 1080)

        setList(listOf(ProxyEntry(scheme = legacyScheme, host = legacyHost, port = legacyPort)))
        Logger.i(TAG) { "Migrated legacy single proxy setting into the proxy list" }

        prefs.edit { putString(Preferences.Key.PROXY_HOST, "") }
    }

    /**
     * Schedule a non-blocking background probe of the active proxy, switching to the next one
     * if it is unreachable.
     */
    fun scheduleCheck() {
        if (!checking.compareAndSet(false, true)) return
        lastCheck = CoroutineScope(Dispatchers.IO).launch {
            try {
                val index = activeIndex()
                val proxy = entryAt(index)?.toProxy() ?: return@launch

                val reachable = healthProbe(proxy)
                Logger.i(TAG) { "Proxy health check: ${if (reachable) "reachable" else "unreachable"}" }
                if (!reachable) switchToNextProxy(index)
            } finally {
                checking.set(false)
            }
        }
    }

    /**
     * Blocking probe used by the "Test proxy" button, over the currently active proxy.
     * Returns true if the proxy is reachable; shows a failure toast otherwise.
     * Routing is unaffected — it already uses the proxy when enabled.
     */
    fun recheckWithFeedback(): Boolean {
        val proxy = currentProxy()
        val reachable = proxy?.let(::probe) == true
        if (!reachable && Preferences.IS_PROXY_ENABLED.value)
            Toaster.w(R.string.error_failed_to_verify_proxy)
        return reachable
    }

    /** Probe every configured entry's reachability, independent of the sticky-switch logic. */
    fun probeAll(): Map<ProxyEntry, Boolean> =
        list().associateWith { probe(it.toProxy()) }

    private fun probe(proxy: Proxy): Boolean =
        runCatching {
            OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(3, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
                .newCall(Request.Builder().head().url("https://www.youtube.com/generate_204").build())
                .execute()
                .use { it.isSuccessful }
        }.onFailure { err ->
            Logger.e(err, TAG) { "Proxy probe failed for $proxy" }
        }.getOrDefault(false)
}
