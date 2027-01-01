package app.kreate.android.spotify

import io.ktor.client.plugins.ResponseException
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** YouTube answered a search with its block page: further searches would only get the same. */
internal class SearchBlockedException( cause: Throwable ) : IOException( "YouTube Music search is blocked", cause )

/** Google's "automated queries" page, see `ProxyRouting`. API errors are JSON. */
internal fun Throwable.isSearchBlock(): Boolean =
    this is ResponseException
        && (response.status.value == 403 || response.status.value == 429)
        && response.contentType()?.match( ContentType.Text.Html ) == true

/** [tried] holds the items which got an answer, [found] the matches among them. */
internal class Matches<T, R>( val tried: List<T>, val found: List<R> )

/**
 * [match]es [items], [parallelism] at a time. A [SearchBlockedException] or [timeoutMs] ends
 * it early with what was found until then. With nothing found that is an [IOException].
 */
internal suspend fun <T, R : Any> matchInOrder(
    items: List<T>,
    parallelism: Int,
    timeoutMs: Long,
    match: suspend (T) -> R?
): Matches<T, R> {
    val answered = BooleanArray( items.size )
    val answers = MutableList<R?>( items.size ) { null }

    val stopped: IOException? = try {
        val finished = withTimeoutOrNull( timeoutMs ) {
            items.indices.chunked( parallelism ).forEach { chunk ->
                coroutineScope {
                    chunk.map { i ->
                        async {
                            val answer = match( items[i] )
                            // A cancelled search comes back as "not found"
                            ensureActive()
                            answers[i] = answer
                            answered[i] = true
                        }
                    }.awaitAll()
                }
            }
        }
        if( finished == null ) IOException( "Matching took longer than $timeoutMs ms" ) else null
    } catch( e: SearchBlockedException ) {
        e
    }

    val found = answers.filterNotNull()
    if( stopped != null && found.isEmpty() ) throw stopped

    return Matches( items.filterIndexed { i, _ -> answered[i] }, found )
}
