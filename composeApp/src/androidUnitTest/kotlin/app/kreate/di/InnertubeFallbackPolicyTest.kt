package app.kreate.di

import it.fast4x.rimusic.service.LoginRequiredException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guards the loop seen in a field logcat on 2026-09-13: `ANDROID` progressive's LOGIN_REQUIRED
 * used to re-enter `IOS` (because the retry-once-with-a-pot branch checked
 * `poToken == null` but not `method == METHOD_IOS`), which then fell back to `ANDROID` again —
 * 241 iterations in 80s with no depth guard. [nextFallback] is the pure decision table that
 * replaced that ad-hoc `if`/`catch` logic; every rung's next hop is asserted here so the chain's
 * termination no longer depends on getting a scattered set of conditionals right.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InnertubeFallbackPolicyTest {

    private val loginRequired = RungFailure.Threw(LoginRequiredException("bot check"))
    private val otherException = RungFailure.Threw(RuntimeException("boom"))
    private val urlRejected = RungFailure.UrlRejected

    @Test
    fun visionOsLoginRequiredWithoutPotRetriesVisionOsWithPot() {
        assertEquals(
            Fallback(METHOD_VISIONOS, withPoToken = true),
            nextFallback(METHOD_VISIONOS, loginRequired, hadPoToken = false)
        )
    }

    @Test
    fun visionOsLoginRequiredWithPotFallsToIos() {
        assertEquals(
            Fallback(METHOD_IOS, withPoToken = true),
            nextFallback(METHOD_VISIONOS, loginRequired, hadPoToken = true)
        )
    }

    @Test
    fun visionOsOtherExceptionFallsToIos() {
        assertEquals(
            Fallback(METHOD_IOS, withPoToken = true),
            nextFallback(METHOD_VISIONOS, otherException, hadPoToken = false)
        )
    }

    /** #887: a VISIONOS url is teaser-blocked by chance per response; one fresh response first. */
    @Test
    fun visionOsUrlRejectedRetriesVisionOsFreshOnce() {
        assertEquals(
            Fallback(METHOD_VISIONOS, withPoToken = false, fresh = true),
            nextFallback(METHOD_VISIONOS, urlRejected, hadPoToken = false, hadFreshRetry = false)
        )
    }

    @Test
    fun visionOsUrlRejectedAfterFreshRetryFallsToIos() {
        assertEquals(
            Fallback(METHOD_IOS, withPoToken = true),
            nextFallback(METHOD_VISIONOS, urlRejected, hadPoToken = false, hadFreshRetry = true)
        )
    }

    @Test
    fun freshRetryKeepsAnExistingPoToken() {
        assertEquals(
            Fallback(METHOD_VISIONOS, withPoToken = true, fresh = true),
            nextFallback(METHOD_VISIONOS, urlRejected, hadPoToken = true, hadFreshRetry = false)
        )
    }

    @Test
    fun noFreshRetryForIosOrAndroid() {
        assertEquals(
            Fallback(METHOD_ANDROID, withPoToken = false),
            nextFallback(METHOD_IOS, urlRejected, hadPoToken = true, hadFreshRetry = false)
        )
        assertNull(nextFallback(METHOD_ANDROID, urlRejected, hadPoToken = false, hadFreshRetry = false))
    }

    @Test
    fun visionOsOtherExceptionGetsNoFreshRetry() {
        assertEquals(
            Fallback(METHOD_IOS, withPoToken = true),
            nextFallback(METHOD_VISIONOS, otherException, hadPoToken = false, hadFreshRetry = false)
        )
    }

    @Test
    fun iosLoginRequiredWithoutPotRetriesIosWithPot() {
        assertEquals(
            Fallback(METHOD_IOS, withPoToken = true),
            nextFallback(METHOD_IOS, loginRequired, hadPoToken = false)
        )
    }

    @Test
    fun iosLoginRequiredWithPotFallsToAndroid() {
        assertEquals(
            Fallback(METHOD_ANDROID, withPoToken = false),
            nextFallback(METHOD_IOS, loginRequired, hadPoToken = true)
        )
    }

    @Test
    fun iosOtherExceptionFallsToAndroid() {
        assertEquals(
            Fallback(METHOD_ANDROID, withPoToken = false),
            nextFallback(METHOD_IOS, otherException, hadPoToken = false)
        )
    }

    @Test
    fun iosUrlRejectedFallsToAndroid() {
        assertEquals(
            Fallback(METHOD_ANDROID, withPoToken = false),
            nextFallback(METHOD_IOS, urlRejected, hadPoToken = false)
        )
    }

    /** THE BUG: today this re-enters IOS instead of terminating the chain. */
    @Test
    fun androidLoginRequiredWithoutPotTerminatesChain() {
        assertNull(nextFallback(METHOD_ANDROID, loginRequired, hadPoToken = false))
    }

    @Test
    fun androidLoginRequiredWithPotTerminatesChain() {
        assertNull(nextFallback(METHOD_ANDROID, loginRequired, hadPoToken = true))
    }

    @Test
    fun androidUrlRejectedTerminatesChain() {
        assertNull(nextFallback(METHOD_ANDROID, urlRejected, hadPoToken = false))
    }

    @Test
    fun androidOtherExceptionTerminatesChain() {
        assertNull(nextFallback(METHOD_ANDROID, otherException, hadPoToken = false))
    }

    @Test
    fun chainTerminatesEvenWhenEveryRungReportsLoginRequired() {
        var method = METHOD_VISIONOS
        var hadPoToken = false
        var steps = 0

        while (true) {
            val next = nextFallback(method, loginRequired, hadPoToken) ?: break
            steps++
            assertTrue(steps <= 4, "fallback chain did not terminate within 4 hops")
            hadPoToken = next.method == method || next.withPoToken
            method = next.method
        }
    }
}
