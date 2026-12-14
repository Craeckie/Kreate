package app.kreate.android.spotify

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.kreate.android.R
import app.kreate.android.service.SongRematcher
import app.kreate.util.toDuration
import co.touchlab.kermit.Logger
import it.fast4x.innertube.Innertube
import it.fast4x.innertube.models.bodies.SearchBody
import it.fast4x.innertube.requests.searchPage
import it.fast4x.innertube.utils.from
import it.fast4x.rimusic.utils.asMediaItem
import it.fast4x.rimusic.utils.enqueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.knighthat.innertube.UserAgents
import me.knighthat.utils.Toaster
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.koin.java.KoinJavaComponent
import java.io.IOException
import kotlin.time.Duration

/**
 * "Spotify recommendations" for a song: the song is looked up on Spotify, the web player's
 * playlist extender suggests similar tracks, and each suggestion is matched back to a YouTube
 * Music song. Works with the anonymous web-player token, so no Spotify account is involved.
 *
 * The endpoints are undocumented and can change; every failure ends in a toast, never a crash.
 * One call per user action, cached per seed song, to stay at a person's pace.
 */
object SpotifyRecommendations {

    private val logger = Logger.withTag( "SpotifyRecommendations" )
    private val scope = CoroutineScope( SupervisorJob() + Dispatchers.IO )
    private val sessionLock = Mutex()
    private var session: SpotifySession? = null
    private val cache = object : LinkedHashMap<String, List<MediaItem>>( 16, 0.75f, true ) {
        override fun removeEldestEntry( eldest: MutableMap.MutableEntry<String, List<MediaItem>>? ) = size > 20
    }

    /** Anonymous tokens last about an hour; renew well before that. */
    private const val SESSION_TTL_MS = 40 * 60 * 1000L
    private const val NUM_RESULTS = 20
    private const val MATCH_PARALLELISM = 4
    private val JSON = "application/json".toMediaType()

    class SpotifyException( message: String ) : IOException( message )
    private class HttpStatus( val code: Int ) : IOException( "HTTP $code" )

    private val http: OkHttpClient by lazy { KoinJavaComponent.get( OkHttpClient::class.java ) }

    /** Menu entry point: looks up recommendations in the background and enqueues them. */
    @OptIn(UnstableApi::class)
    fun enqueueFor( context: Context, player: Player, mediaItem: MediaItem ) {
        val appContext = context.applicationContext
        val title = mediaItem.mediaMetadata.title?.toString()
        if( title.isNullOrBlank() ) return
        val artist = mediaItem.mediaMetadata.artist?.toString()

        Toaster.i( appContext.getString( R.string.spotify_recommendations_searching ) )
        scope.launch {
            val result = runCatching { recommend( appContext, title, artist, mediaItem.mediaId ) }
            withContext( Dispatchers.Main ) {
                result.onSuccess { (items, missed) ->
                    if( items.isEmpty() ) {
                        Toaster.w( appContext.getString( R.string.spotify_recommendations_none ) )
                    } else {
                        player.enqueue( items, appContext )
                        Toaster.i( appContext.resources.getQuantityString(
                            R.plurals.spotify_recommendations_added, items.size, items.size, missed
                        ) )
                    }
                }.onFailure { err ->
                    logger.w( err ) { "Spotify recommendations failed for \"$title\"" }
                    val msg = (err as? SpotifyException)?.message
                        ?: appContext.getString( R.string.spotify_recommendations_failed )
                    Toaster.e( msg )
                }
            }
        }
    }

    /** Returns the matched YouTube Music items and how many suggestions found no match. */
    suspend fun recommend( context: Context, title: String, artist: String?, seedMediaId: String ): Pair<List<MediaItem>, Int> {
        synchronized( cache ) { cache[seedMediaId] }?.let { return it to 0 }

        val term = listOfNotNull( SpotifyApi.cleanTitle( title ), artist?.takeIf { it.isNotBlank() } ).joinToString( " " )
        val seed = SpotifyApi.pickSeed( title, artist, search( context, term ) )
            ?: throw SpotifyException( context.getString( R.string.spotify_recommendations_seed_not_found ) )
        logger.i { "Seed \"$title\" → spotify:track:${seed.id}" }

        val suggestions = withSession( context, term ) { s ->
            SpotifyApi.parseExtend( post( SpotifyApi.EXTEND_URL, SpotifyApi.extendBody( listOf( seed.id ), listOf( seed.id ), NUM_RESULTS ), s.bearer ) )
        }
        logger.i { "Spotify suggested ${suggestions.size} tracks" }

        val matched = suggestions.chunked( MATCH_PARALLELISM ).flatMap { batch ->
            coroutineScope { batch.map { async { matchOnYouTube( it ) } }.awaitAll() }
        }
        val items = matched.filterNotNull()
            .map { it.asMediaItem }
            .filter { it.mediaId != seedMediaId }
            .distinctBy { it.mediaId }
        val missed = suggestions.size - matched.count { it != null }
        if( items.isNotEmpty() ) synchronized( cache ) { cache[seedMediaId] = items }
        return items to missed
    }

    private suspend fun search( context: Context, term: String ): List<SpotifyTrack> =
        withSession( context, term ) { s ->
            SpotifyApi.parseSearch( post( SpotifyApi.SEARCH_URL, SpotifyApi.searchBody( term, s.searchHash ?: SpotifyApi.DEFAULT_SEARCH_HASH ), s.bearer ) )
        }

    /**
     * Runs [call] with a session; on 401 (token expired) or 412 (stale search hash) it opens
     * the page once more for a fresh token/hash and retries once.
     */
    private suspend fun <T> withSession( context: Context, term: String, call: (SpotifySession) -> T ): T {
        val first = session( context, term, forceNew = false )
        return try {
            call( first )
        } catch( e: HttpStatus ) {
            if( e.code != 401 && e.code != 412 ) throw SpotifyException( "Spotify: HTTP ${e.code}" )
            logger.i { "HTTP ${e.code}; renewing the web-player session" }
            val fresh = session( context, term, forceNew = true )
            try {
                call( fresh )
            } catch( e2: HttpStatus ) {
                throw SpotifyException( "Spotify: HTTP ${e2.code}" )
            }
        }
    }

    private suspend fun session( context: Context, term: String, forceNew: Boolean ): SpotifySession =
        sessionLock.withLock {
            val current = session
            if( !forceNew && current != null && System.currentTimeMillis() - current.obtainedAtMs < SESSION_TTL_MS )
                return current
            val fresh = SpotifyWebSession.capture( context, term )
                ?: throw SpotifyException( context.getString( R.string.spotify_recommendations_no_token ) )
            // Keep a hash we already know works if this page load did not search.
            val merged = if( fresh.searchHash == null ) fresh.copy( searchHash = current?.searchHash ) else fresh
            session = merged
            merged
        }

    private fun post( url: String, body: String, bearer: String ): String {
        val request = Request.Builder()
            .url( url )
            .header( "authorization", "Bearer $bearer" )
            .header( "user-agent", UserAgents.CHROME_WINDOWS )
            .header( "accept", "application/json" )
            .post( body.toRequestBody( JSON ) )
            .build()
        http.newCall( request ).execute().use { response ->
            if( !response.isSuccessful ) throw HttpStatus( response.code )
            return response.body.string()
        }
    }

    // --- YouTube Music side -----------------------------------------------------

    private fun durationSec( text: String? ): Long? {
        val d: Duration = text.toDuration()
        return d.inWholeSeconds.takeIf { it > 0 }
    }

    internal suspend fun matchOnYouTube( track: SpotifyTrack ): Innertube.SongItem? {
        val query = SongRematcher.filteredText( "${SpotifyApi.cleanTitle( track.name )} ${track.artists.firstOrNull().orEmpty()}" )
        val results = runCatching {
            Innertube.searchPage(
                body = SearchBody( query = query, params = Innertube.SearchFilter.Song.value ),
                fromMusicShelfRendererContent = Innertube.SongItem.Companion::from
            )?.getOrNull()?.items.orEmpty()
        }.getOrDefault( emptyList() )

        val candidates = results.map { item ->
            SpotifyApi.Candidate(
                key = item.key,
                title = item.info?.name.orEmpty(),
                artists = item.authors?.mapNotNull { it.name }.orEmpty(),
                durationSec = durationSec( item.durationText )
            )
        }
        val pick = SpotifyApi.pickMatch( track, candidates ) ?: return null
        return results.firstOrNull { it.key == pick.key }
    }
}
