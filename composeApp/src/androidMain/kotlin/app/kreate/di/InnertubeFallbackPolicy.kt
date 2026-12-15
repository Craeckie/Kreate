package app.kreate.di

import app.kreate.android.utils.ProxyExhaustedException
import co.touchlab.kermit.Logger
import it.fast4x.rimusic.service.LoginRequiredException
import it.fast4x.rimusic.service.StreamBlockedException
import it.fast4x.rimusic.service.UnplayableException
import java.io.IOException


internal const val METHOD_VISIONOS = 0
internal const val METHOD_ANDROID = 1
internal const val METHOD_IOS = 2

internal fun methodName(method: Int): String = when (method) {
    METHOD_VISIONOS -> "VISIONOS"
    METHOD_ANDROID  -> "ANDROID"
    METHOD_IOS      -> "IOS"
    else            -> "unknown($method)"
}

/** Why the current rung did not produce a playable url. */
internal sealed interface RungFailure {
    /** The player response was fine but [validateStreamUrl] rejected the url (teaser-block). */
    data object UrlRejected : RungFailure
    /** The rung threw; [cause] is the exception. */
    data class Threw(val cause: Throwable) : RungFailure
}

/** What one rung produced: a [value], or the [RungFailure] that sends the chain onwards. */
internal sealed interface RungOutcome<out T> {
    data class Resolved<T>(val value: T) : RungOutcome<T>
    data class Failed(val failure: RungFailure) : RungOutcome<Nothing>
}

/**
 * The next rung to try. [withPoToken] = attach a PO token (generate one if the caller has none).
 * [fresh] marks a retry of the same rung with a new player request, offered because the last url
 * was rejected: VISIONOS urls are teaser-blocked by chance per player response, and a new
 * response is usually fine.
 */
internal data class Fallback(val method: Int, val withPoToken: Boolean, val fresh: Boolean = false)

/**
 * Pure fallback table for the resolver chain. Returns `null` when the chain is exhausted and the
 * caller must throw. Terminates by construction: ANDROID never returns a next rung, the
 * same-method pot retry is offered only when [hadPoToken] is false, and the fresh VISIONOS retry
 * only when [hadFreshRetry] is false.
 */
internal fun nextFallback(
    method: Int,
    failure: RungFailure,
    hadPoToken: Boolean,
    hadFreshRetry: Boolean = false
): Fallback? {
    val loginRequired = failure is RungFailure.Threw && failure.cause is LoginRequiredException
    return when (method) {
        METHOD_VISIONOS -> when {
            loginRequired && !hadPoToken -> Fallback(METHOD_VISIONOS, withPoToken = true)
            failure is RungFailure.UrlRejected && !hadFreshRetry ->
                Fallback(METHOD_VISIONOS, withPoToken = hadPoToken, fresh = true)
            else                         -> Fallback(METHOD_IOS, withPoToken = true)
        }
        METHOD_IOS -> when {
            loginRequired && !hadPoToken -> Fallback(METHOD_IOS, withPoToken = true)
            else                         -> Fallback(METHOD_ANDROID, withPoToken = false)
        }
        else -> null   // ANDROID progressive is the last rung, whatever went wrong
    }
}

/**
 * Whether a failure that exhausted the whole chain is plausibly caused by the active proxy (or
 * the device's own IP), so that switching to another proxy may fix it. [IOException] covers a
 * blocked or dead proxy; [LoginRequiredException] covers YouTube's "confirm you're not a bot" IP
 * flag, which every client reports alike and another exit clears. Any LOGIN_REQUIRED counts, not
 * only bot checks: the reason is localised, and an age gate costs at most one pass per proxy.
 */
internal fun isProxyPlausible(e: Throwable): Boolean =
    e is IOException || e is LoginRequiredException

private val BOT_WORD = Regex("""\bbots?\b""", RegexOption.IGNORE_CASE)

/** Whether [e] is YouTube's "Sign in to confirm you're not a bot" — an IP flag, not a content gate. */
internal fun isBotCheck(e: Throwable?): Boolean =
    e is LoginRequiredException && e.message?.let { BOT_WORD.containsMatchIn(it) } == true

/**
 * The exception that ends an exhausted chain whose last rung failed with [failure].
 * [sawUrlRejected] = some rung of this resolution returned a url that [RungFailure.UrlRejected]
 * marked teaser-blocked: then the song is available and only its urls were blocked, so the
 * result is [StreamBlockedException] (no rematch), even if the last rung failed differently.
 * Proxy-plausible failures are wrapped in [ProxyExhaustedException] for `retryAcrossProxies`.
 */
internal fun terminalException(failure: RungFailure, sawUrlRejected: Boolean): Throwable {
    if (sawUrlRejected || failure is RungFailure.UrlRejected)
        return ProxyExhaustedException(StreamBlockedException("Stream url blocked past the teaser"))
    val e = (failure as RungFailure.Threw).cause
    return if (isProxyPlausible(e)) ProxyExhaustedException(e) else e
}

private val chainLogger = Logger.withTag("dataspec")

/**
 * Walks the resolver chain from VISIONOS: calls [rung] once per hop, asks [nextFallback] where to
 * go after a failure, and returns the first resolved value. A loop, not a recursion, so a failure
 * of a deeper rung can never be caught by an earlier rung's handler and start the chain again
 * (it ran twice, logging the wrong rung names, before 2026-12-15).
 *
 * [getPoToken] produces a PO token when a rung needs one (`null` = none available). [exhausted]
 * runs when no rung is left; it gets the last rung, its failure and whether any url was rejected
 * on the way, and must throw. [maxDepth] caps the hops regardless of the table.
 */
internal suspend fun <T, P : Any> runResolverChain(
    songId: String,
    maxDepth: Int,
    getPoToken: () -> P?,
    rung: suspend (method: Int, poToken: P?) -> RungOutcome<T>,
    exhausted: (method: Int, failure: RungFailure, sawUrlRejected: Boolean) -> Nothing
): T {
    var method = METHOD_VISIONOS
    var poToken: P? = null
    var hadFreshRetry = false
    var sawUrlRejected = false
    var depth = 0

    while (true) {
        val failure = when (val outcome = rung(method, poToken)) {
            is RungOutcome.Resolved -> return outcome.value
            is RungOutcome.Failed   -> outcome.failure
        }
        if (failure is RungFailure.UrlRejected) sawUrlRejected = true

        if (depth >= maxDepth) {
            chainLogger.w { "Resolver chain for $songId exceeded $maxDepth hops; giving up" }
            throw ProxyExhaustedException(UnplayableException("resolver chain exhausted"))
        }

        var next = nextFallback(method, failure, hadPoToken = poToken != null, hadFreshRetry)
        var pot: P? = null
        if (next?.withPoToken == true) {
            pot = poToken ?: getPoToken()
            if (pot == null && next.method == method && !next.fresh) {
                // A same-rung retry needs a pot we cannot produce: behave as if that retry had
                // already failed, so the chain moves on instead of calling the same rung again
                // with the same (null) pot it just failed with.
                // The next rung then starts without one and attempts its own pot retry.
                next = nextFallback(method, failure, hadPoToken = true, hadFreshRetry)
                pot = null
            }
        }

        if (next == null) exhausted(method, failure, sawUrlRejected)

        val why = when (failure) {
            is RungFailure.UrlRejected -> "url failed validation"
            is RungFailure.Threw       -> "${failure.cause::class.simpleName}: ${failure.cause.message}"
        }
        val target = when {
            next.fresh -> "${methodName(next.method)} again (fresh retry)"
            else       -> methodName(next.method)
        }
        chainLogger.i { "${methodName(method)} failed for $songId ($why); trying $target${if (pot != null) " with PO token" else ""}" }

        if (next.fresh) hadFreshRetry = true
        method = next.method
        poToken = pot
        depth++
    }
}
