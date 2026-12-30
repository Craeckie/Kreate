package app.kreate.android.utils

import android.app.Application
import android.os.Looper
import app.kreate.android.Preferences
import app.kreate.di.preferencesModule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.net.URI
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProxyManagerTest {

    private val first = ProxyEntry(host = "127.0.0.1", port = 1)
    private val second = ProxyEntry(host = "127.0.0.1", port = 2)

    private val networkProbe = ProxyManager.healthProbe

    @Before
    fun setUp() {
        val app: Application = RuntimeEnvironment.getApplication()
        startKoin {
            androidContext(app)
            modules(preferencesModule)
        }
        Preferences.IS_PROXY_ENABLED.value = true
        ProxyManager.setList(listOf(first, second))
        Preferences.PROXY_ACTIVE_INDEX.value = 0
        ProxyManager.loadActiveIndex()
    }

    @After
    fun tearDown() {
        ProxyManager.healthProbe = networkProbe
        stopKoin()
    }

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    private fun failConnect(proxyReachable: Boolean) {
        ProxyManager.healthProbe = { proxyReachable }
        ProxyManager.onConnectFailed(URI("https://www.youtube.com/"))
        runBlocking { ProxyManager.lastCheck!!.join() }
        idleMainLooper()
    }

    @Test
    fun `a switch from a background thread applies at once and is persisted on the main thread`() {
        thread { ProxyManager.switchToNextProxy(0) }.join()

        assertEquals(second.toProxy(), ProxyManager.currentProxy())

        idleMainLooper()
        assertEquals(1, Preferences.PROXY_ACTIVE_INDEX.value)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `a failed connect keeps a proxy that is still reachable`() {
        failConnect(proxyReachable = true)

        assertEquals(0, ProxyManager.activeIndex())
        assertEquals(0, Preferences.PROXY_ACTIVE_INDEX.value)
    }

    @Test
    fun `a failed connect switches away from an unreachable proxy`() {
        failConnect(proxyReachable = false)

        assertEquals(1, ProxyManager.activeIndex())
        assertEquals(1, Preferences.PROXY_ACTIVE_INDEX.value)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun `removing the active entry moves the pointer back to the first`() {
        ProxyManager.switchToNextProxy(0)

        ProxyManager.removeEntry(second)

        assertEquals(0, ProxyManager.activeIndex())
        assertEquals(0, Preferences.PROXY_ACTIVE_INDEX.value)
    }
}
