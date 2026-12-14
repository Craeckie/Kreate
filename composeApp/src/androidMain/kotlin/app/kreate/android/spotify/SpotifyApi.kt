package app.kreate.android.spotify

import app.kreate.android.service.SongRematcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs

/** A track as Spotify's web player endpoints describe it. */
data class SpotifyTrack(
    val id: String,
    val name: String,
    val artists: List<String>,
    val durationMs: Long?
)

/**
 * Pure request/response handling for the two undocumented web-player endpoints used by
 * [SpotifyRecommendations]: pathfinder `searchTracks` and `playlistextender/extendp`.
 * No I/O here, so it is unit-testable.
 */
object SpotifyApi {

    const val SEARCH_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    const val EXTEND_URL = "https://spclient.wg.spotify.com/playlistextender/extendp/"

    /**
     * Persisted-query hash of `searchTracks`, valid on 2026-12-14. Spotify rotates it with
     * web-player deploys; a stale one gets HTTP 412 and is then recaptured from the page.
     */
    const val DEFAULT_SEARCH_HASH = "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751"

    private val json = Json { ignoreUnknownKeys = true }

    fun searchBody( term: String, hash: String, limit: Int = 5 ): String =
        buildJsonObject {
            put( "operationName", "searchTracks" )
            putJsonObject( "variables" ) {
                put( "searchTerm", term )
                put( "offset", 0 )
                put( "limit", limit )
                put( "numberOfTopResults", limit )
                put( "includeAudiobooks", false )
                put( "includePreReleases", false )
                put( "includeAlbumPreReleases", false )
                put( "includeAuthors", false )
                put( "includeEpisodeContentRatingsV2", false )
            }
            putJsonObject( "extensions" ) {
                putJsonObject( "persistedQuery" ) {
                    put( "version", 1 )
                    put( "sha256Hash", hash )
                }
            }
        }.toString()

    fun extendBody( seedTrackIds: List<String>, skipTrackIds: List<String>, numResults: Int ): String =
        buildJsonObject {
            put( "playlistURI", "" )
            put( "trackIDs", buildJsonArray { seedTrackIds.forEach { add( it.toJsonPrimitive() ) } } )
            put( "trackSkipIDs", buildJsonArray { skipTrackIds.forEach { add( it.toJsonPrimitive() ) } } )
            put( "numResults", numResults )
        }.toString()

    private fun String.toJsonPrimitive() = JsonPrimitive( this )

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
    private fun JsonElement?.str(): String? = runCatching { this?.jsonPrimitive?.content }.getOrNull()

    /** Parses a `searchTracks` response into tracks, in Spotify's relevance order. */
    fun parseSearch( body: String ): List<SpotifyTrack> {
        val items = json.parseToJsonElement( body ).obj()
            ?.get( "data" ).obj()
            ?.get( "searchV2" ).obj()
            ?.get( "tracksV2" ).obj()
            ?.get( "items" ).arr()
            ?: return emptyList()
        return items.mapNotNull { item ->
            val data = item.obj()?.get( "item" ).obj()?.get( "data" ).obj() ?: return@mapNotNull null
            val id = data["id"].str() ?: return@mapNotNull null
            val name = data["name"].str() ?: return@mapNotNull null
            val artists = data["artists"].obj()?.get( "items" ).arr()
                ?.mapNotNull { it.obj()?.get( "profile" ).obj()?.get( "name" ).str() }
                .orEmpty()
            val duration = data["duration"].obj()?.get( "totalMilliseconds" )
                ?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
            SpotifyTrack( id, name, artists, duration )
        }
    }

    /** Parses an `extendp` response into the recommended tracks. */
    fun parseExtend( body: String ): List<SpotifyTrack> {
        val tracks = json.parseToJsonElement( body ).obj()?.get( "recommendedTracks" ).arr()
            ?: return emptyList()
        return tracks.mapNotNull { t ->
            val o = t.obj() ?: return@mapNotNull null
            val id = o["id"].str() ?: return@mapNotNull null
            val name = o["name"].str() ?: return@mapNotNull null
            val artists = o["artists"].arr()?.mapNotNull { it.obj()?.get( "name" ).str() }.orEmpty()
            val duration = runCatching { o["duration"]?.jsonPrimitive?.longOrNull }.getOrNull()
            SpotifyTrack( id, name, artists, duration )
        }
    }

    // --- Matching -------------------------------------------------------------

    /**
     * Drops Spotify's version suffixes ("Zombie - 2025 Remastered", "Song - Live at …") and
     * featured-artist parentheses, which YouTube Music titles usually don't carry.
     */
    fun cleanTitle( title: String ): String =
        title
            .replace( Regex( """\s+-\s+.*$""" ), "" )
            .replace( Regex( """\s*[(\[](feat\.?|ft\.?|with)\s[^)\]]*[)\]]""", RegexOption.IGNORE_CASE ), "" )
            .trim()
            .ifEmpty { title }

    private fun tokens( text: String ): Set<String> =
        SongRematcher.filteredText( text ).split( " " ).filter { it.isNotBlank() }.toSet()

    private fun jaccard( a: Set<String>, b: Set<String> ): Double {
        if( a.isEmpty() || b.isEmpty() ) return 0.0
        return a.intersect( b ).size.toDouble() / a.union( b ).size
    }

    /** A YouTube Music search result reduced to what matching needs. */
    data class Candidate( val key: String, val title: String, val artists: List<String>, val durationSec: Long? )

    /**
     * Best candidate for [track], or null if none is credible: the title must mostly agree, an
     * artist must be shared, and the duration (when both sides know it) within 10 seconds.
     */
    fun pickMatch( track: SpotifyTrack, candidates: List<Candidate> ): Candidate? {
        val titleTokens = tokens( cleanTitle( track.name ) )
        val artistTokens = tokens( track.artists.joinToString( " " ) )
        val trackSec = track.durationMs?.div( 1000 )
        return candidates
            .filter { it.key.isNotBlank() }
            .map { c -> c to jaccard( titleTokens, tokens( c.title ) ) }
            .filter { (c, sim) ->
                val artistOk = artistTokens.intersect( tokens( c.artists.joinToString( " " ) ) ).isNotEmpty()
                val durationOk = trackSec == null || c.durationSec == null || abs( trackSec - c.durationSec ) <= 10
                sim >= 0.5 && artistOk && durationOk
            }
            .maxByOrNull { it.second }
            ?.first
    }

    /** The Spotify search result that best stands for a seed song, preferring an artist match. */
    fun pickSeed( title: String, artist: String?, results: List<SpotifyTrack> ): SpotifyTrack? {
        if( results.isEmpty() ) return null
        val artistTokens = tokens( artist.orEmpty() )
        val titleTokens = tokens( cleanTitle( title ) )
        return results.firstOrNull { r ->
            tokens( r.artists.joinToString( " " ) ).intersect( artistTokens ).isNotEmpty()
                && jaccard( titleTokens, tokens( cleanTitle( r.name ) ) ) >= 0.5
        } ?: results.firstOrNull { r ->
            jaccard( titleTokens, tokens( cleanTitle( r.name ) ) ) >= 0.5
        }
    }
}
