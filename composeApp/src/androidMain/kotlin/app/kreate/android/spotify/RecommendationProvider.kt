package app.kreate.android.spotify

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.kreate.android.Preferences
import app.kreate.android.R
import app.kreate.database.models.Song
import co.touchlab.kermit.Logger
import it.fast4x.innertube.Innertube
import it.fast4x.rimusic.utils.asMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.knighthat.utils.Toaster
import org.koin.java.KoinJavaComponent

/**
 * Routes radio and the smart recommendations of local playlists to the source chosen in
 * [Preferences.RECOMMENDATION_SOURCE]. With Spotify chosen, a failure (unreachable, nothing
 * matched) shows a toast and falls back to YouTube Music, so the queue is never left empty.
 *
 * Upstream code calls in through two small hooks: [startRadio] at the top of
 * `StatefulPlayerImpl.startRadio`, and [playlistSuggestions] in `LocalPlaylistViewModel`.
 */
object RecommendationProvider {

    private val logger = Logger.withTag( "RecommendationProvider" )
    private val context: Context by lazy { KoinJavaComponent.get( Context::class.java ) }

    /** Songs asked for per radio round; about 10 % don't match on YouTube Music. */
    internal const val RADIO_RESULTS = 25
    /** Seeds taken from a playlist for its suggestions. */
    internal const val PLAYLIST_SEEDS = 5

    private val radioMemory = RadioMemory()

    private val spotifySelected: Boolean
        get() = Preferences.RECOMMENDATION_SOURCE.value == RecommendationSource.SPOTIFY

    /**
     * Fills the queue from Spotify when it is the selected source. Returns `true` if it did,
     * `false` if the caller should go on with its YouTube Music radio: Spotify isn't selected,
     * or it failed (a toast says so). Call from the radio coroutine, after the seed plays.
     */
    suspend fun startRadio( player: Player, mediaItem: MediaItem, append: Boolean ): Boolean =
        route(
            spotifySelected = spotifySelected,
            spotify = {
                spotifyRadio( mediaItem ).takeIf { it.isNotEmpty() }?.let { items ->
                    withContext( Dispatchers.Main ) { replaceUpcoming( player, mediaItem, items, append ) }
                    true
                }
            },
            onFallback = { err -> fallbackNotice( "radio for ${mediaItem.mediaId}", err ) },
            youtube = { false }
        )

    private suspend fun spotifyRadio( mediaItem: MediaItem ): List<MediaItem> = withContext( Dispatchers.IO ) {
        val title = mediaItem.mediaMetadata.title?.toString()
        require( !title.isNullOrBlank() ) { "seed has no title" }
        val seed = SpotifyRecommendations.Seed( mediaItem.mediaId, title, mediaItem.mediaMetadata.artist?.toString() )

        val skip = radioMemory.skipFor( mediaItem.mediaId )
        val batch = SpotifyRecommendations.recommend( context, listOf( seed ), skip, RADIO_RESULTS )
        logger.i { "Spotify radio for ${mediaItem.mediaId}: ${batch.songs.size} matched, ${batch.missed} not found" }
        logger.i { "Spotify radio for ${mediaItem.mediaId} enqueues: ${batch.songs.joinToString( " " ) { it.key }}" }
        radioMemory.record( mediaItem.mediaId, batch.songs.map { it.key }, batch.spotifyIds )
        batch.songs.map { it.asMediaItem }
    }

    /**
     * Same queue handling as the YouTube Music radio in `StatefulPlayerImpl.startRadio`: without
     * [append], the seed stays as the current song, the songs after it are replaced.
     */
    private fun replaceUpcoming( player: Player, seed: MediaItem, items: List<MediaItem>, append: Boolean ) {
        with( player ) {
            val curIndex = currentMediaItemIndex
            val endIndex = mediaItemCount
            if( !append && mediaItemCount > 1 ) {
                moveMediaItem( curIndex, 0 )
                removeMediaItems( curIndex + 1, endIndex )
            }
            val queued = (0 until mediaItemCount).map { getMediaItemAt( it ).mediaId }.toSet()
            addMediaItems( items.filter { it.mediaId != seed.mediaId && it.mediaId !in queued } )
        }
    }

    /**
     * Songs to suggest in a local playlist. With Spotify selected, up to [PLAYLIST_SEEDS]
     * random [songs] seed one request; otherwise, or if Spotify fails, [youtube] runs as before.
     * The caller keeps filtering out songs already in the playlist and taking `count`.
     */
    suspend fun playlistSuggestions(
        songs: List<Song>,
        count: Int,
        youtube: suspend () -> List<Innertube.SongItem>?
    ): List<Innertube.SongItem>? {
        if( songs.isEmpty() ) return youtube()
        return route(
            spotifySelected = spotifySelected,
            spotify = {
                withContext( Dispatchers.IO ) {
                    val seeds = songs.shuffled()
                                     .take( PLAYLIST_SEEDS )
                                     .map { SpotifyRecommendations.Seed( it.id, it.title, it.artistsText ) }
                    val inPlaylist = songs.map { it.id }.toSet()
                    SpotifyRecommendations.recommend( context, seeds, emptyList(), playlistRequestSize( count ) )
                                          .songs
                                          .filter { it.key !in inPlaylist }
                                          .takeIf { it.isNotEmpty() }
                }
            },
            onFallback = { err -> fallbackNotice( "playlist suggestions", err ) },
            youtube = { youtube() }
        )
    }

    private fun fallbackNotice( what: String, err: Throwable? ) {
        if( err == null ) logger.i { "Spotify $what: nothing matched; using YouTube Music" }
        else logger.i( err ) { "Spotify $what failed; using YouTube Music" }
        Toaster.w( context.getString( R.string.recommendation_source_spotify_fallback ) )
    }

    /**
     * [youtube] unless Spotify is selected and [spotify] gives a result. A Spotify error or a
     * `null` (nothing usable) calls [onFallback] and then [youtube]; cancellation propagates.
     */
    internal suspend fun <T> route(
        spotifySelected: Boolean,
        spotify: suspend () -> T?,
        onFallback: (Throwable?) -> Unit,
        youtube: suspend () -> T
    ): T {
        if( !spotifySelected ) return youtube()
        val result = try {
            spotify()
        } catch( e: CancellationException ) {
            throw e
        } catch( e: Exception ) {
            currentCoroutineContext().ensureActive()
            onFallback( e )
            return youtube()
        }
        if( result == null ) {
            currentCoroutineContext().ensureActive()
            onFallback( null )
            return youtube()
        }
        return result
    }

    /** Asks for half again as many as shown, to make up for songs not found on YouTube Music. */
    internal fun playlistRequestSize( count: Int ): Int = ( count * 3 / 2 ).coerceIn( 10, 50 )

    /**
     * Remembers what one radio has already brought, so the auto-fill (which re-runs the radio
     * from the now-playing song) gets new songs instead of the same batch. A radio started on
     * a song that this radio did not bring starts over with an empty skip list.
     */
    internal class RadioMemory( private val maxSkip: Int = 300 ) {

        private val radioMediaIds = HashSet<String>()
        private val skip = LinkedHashSet<String>()

        /** The Spotify IDs to skip for a radio seeded with [seedMediaId]. */
        @Synchronized
        fun skipFor( seedMediaId: String ): List<String> {
            if( seedMediaId !in radioMediaIds ) {
                radioMediaIds.clear()
                skip.clear()
            }
            return skip.toList()
        }

        @Synchronized
        fun record( seedMediaId: String, mediaIds: List<String>, spotifyIds: List<String> ) {
            radioMediaIds += seedMediaId
            radioMediaIds += mediaIds
            skip += spotifyIds
            while( skip.size > maxSkip ) skip.remove( skip.first() )
        }
    }
}
