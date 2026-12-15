package app.kreate.di

import app.kreate.android.utils.ProxyExhaustedException
import it.fast4x.rimusic.service.LoginRequiredException
import it.fast4x.rimusic.service.PlayableFormatNotFoundException
import it.fast4x.rimusic.service.StreamBlockedException
import it.fast4x.rimusic.service.UnplayableException
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * Drives [runResolverChain] with a fake rung. Guards #887: the chain used to recurse inside each
 * rung's `try`, so an exception from ANDROID was caught by IOS and VISIONOS again and the whole
 * chain ran twice; and a teaser-blocked url ended as `PlayableFormatNotFoundException`, which
 * the player treats as "video gone" and rematches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResolverChainTest {

    private data class Call(val method: Int, val pot: String?)

    private class FakeRungs(val outcomes: (Int, Int) -> RungOutcome<String>) {
        val calls = mutableListOf<Call>()
        suspend fun rung(method: Int, pot: String?): RungOutcome<String> {
            calls += Call(method, pot)
            return outcomes(calls.size - 1, method)
        }
    }

    private fun run(fake: FakeRungs, pot: String? = "POT"): String = runBlocking {
        runResolverChain(
            songId = "vid",
            maxDepth = 6,
            getPoToken = { pot },
            rung = fake::rung,
            exhausted = { _, failure, saw -> throw terminalException(failure, saw) }
        )
    }

    private val rejected = RungOutcome.Failed(RungFailure.UrlRejected)
    private fun threw(e: Throwable) = RungOutcome.Failed(RungFailure.Threw(e))

    /** The #887 log: VISIONOS and IOS urls rejected, ANDROID has no progressive format. */
    @Test
    fun everyRungRunsOnceAndABlockedUrlEndsAsStreamBlocked() {
        val fake = FakeRungs { _, method ->
            if (method == METHOD_ANDROID) threw(PlayableFormatNotFoundException()) else rejected
        }
        val e = assertFailsWith<ProxyExhaustedException> { run(fake) }
        assertIs<StreamBlockedException>(e.cause)
        assertEquals(
            listOf(
                Call(METHOD_VISIONOS, null),
                Call(METHOD_VISIONOS, null),     // fresh retry
                Call(METHOD_IOS, "POT"),
                Call(METHOD_ANDROID, null)
            ),
            fake.calls
        )
    }

    @Test
    fun freshRetryResolvesWithoutTouchingIos() {
        val fake = FakeRungs { i, _ -> if (i == 0) rejected else RungOutcome.Resolved("url") }
        assertEquals("url", run(fake))
        assertEquals(listOf(Call(METHOD_VISIONOS, null), Call(METHOD_VISIONOS, null)), fake.calls)
    }

    @Test
    fun noRejectedUrlKeepsPlayableFormatNotFound() {
        val thrown = PlayableFormatNotFoundException()
        val fake = FakeRungs { _, method ->
            if (method == METHOD_ANDROID) threw(thrown) else threw(RuntimeException("boom"))
        }
        assertSame(thrown, assertFailsWith<PlayableFormatNotFoundException> { run(fake) })
        assertEquals(listOf(METHOD_VISIONOS, METHOD_IOS, METHOD_ANDROID), fake.calls.map { it.method })
    }

    @Test
    fun unplayableStatusStaysUnplayable() {
        val fake = FakeRungs { _, _ -> threw(UnplayableException("Video unavailable")) }
        assertFailsWith<UnplayableException> { run(fake) }
        assertEquals(3, fake.calls.size)
    }

    @Test
    fun loginRequiredEverywhereTerminatesAndGoesToProxyRotation() {
        val fake = FakeRungs { _, _ -> threw(LoginRequiredException("bot")) }
        val e = assertFailsWith<ProxyExhaustedException> { run(fake) }
        assertIs<LoginRequiredException>(e.cause)
        assertEquals(
            listOf(
                Call(METHOD_VISIONOS, null),
                Call(METHOD_VISIONOS, "POT"),
                Call(METHOD_IOS, "POT"),
                Call(METHOD_ANDROID, null)
            ),
            fake.calls
        )
    }

    @Test
    fun withoutAPoTokenTheSameRungIsNotRetried() {
        val fake = FakeRungs { _, _ -> threw(LoginRequiredException("bot")) }
        assertFailsWith<ProxyExhaustedException> { run(fake, pot = null) }
        assertEquals(listOf(METHOD_VISIONOS, METHOD_IOS, METHOD_ANDROID), fake.calls.map { it.method })
    }

    @Test
    fun aRungsExceptionIsNeverCaughtByAnEarlierRung() {
        // A non-Exception error from a deeper rung must escape once, not restart the chain.
        var calls = 0
        assertFailsWith<IllegalStateException> {
            runBlocking {
                runResolverChain<String, String>(
                    songId = "vid",
                    maxDepth = 6,
                    getPoToken = { "POT" },
                    rung = { method, _ ->
                        calls++
                        if (method == METHOD_ANDROID) error("escaped") else rejected
                    },
                    exhausted = { _, f, s -> throw terminalException(f, s) }
                )
            }
        }
        assertEquals(4, calls)
    }
}
