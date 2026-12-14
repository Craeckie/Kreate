package app.kreate.android.spotify

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import it.fast4x.innertube.Innertube
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.Json
import me.knighthat.innertube.Constants
import me.knighthat.innertube.UserAgents
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * Live check of the whole chain with real data: Spotify search → extendp → YouTube Music match.
 * Skipped unless SPOTIFY_BEARER holds a web-player token (an anonymous one is enough: open
 * open.spotify.com logged out and copy the `authorization` header of any spclient request).
 */
class SpotifyRecommendationsLiveTest {

    private val proxy = ( System.getenv( "HTTPS_PROXY" ) ?: System.getenv( "https_proxy" ) )
        ?.let { URI( it ) }
        ?.let { Proxy( Proxy.Type.HTTP, InetSocketAddress( it.host, it.port ) ) }

    private val okHttp = OkHttpClient.Builder().apply { proxy?.let { proxy( it ) } }.build()

    private fun post( url: String, body: String, bearer: String ): String =
        okHttp.newCall(
            Request.Builder().url( url )
                .header( "authorization", "Bearer $bearer" )
                .header( "user-agent", UserAgents.CHROME_WINDOWS )
                .post( body.toRequestBody( "application/json".toMediaType() ) )
                .build()
        ).execute().use { r ->
            check( r.isSuccessful ) { "HTTP ${r.code} from $url" }
            r.body.string()
        }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun seedToYouTubeMusic() = runBlocking {
        val bearer = System.getenv( "SPOTIFY_BEARER" )
        assumeTrue( "SPOTIFY_BEARER not set", !bearer.isNullOrBlank() )

        Innertube.client = HttpClient( OkHttp ) {
            install( ContentNegotiation ) {
                json( Json {
                    encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false
                    classDiscriminatorMode = ClassDiscriminatorMode.NONE
                } )
            }
            install( ContentEncoding ) { gzip( 1f ); deflate( 0.9f ) }
            engine { preconfigured = okHttp }
            defaultRequest {
                url( Constants.YOUTUBE_MUSIC_URL )
                contentType( ContentType.Application.Json )
                url { parameters.append( "prettyPrint", "false" ) }
            }
        }

        val results = SpotifyApi.parseSearch(
            post( SpotifyApi.SEARCH_URL, SpotifyApi.searchBody( "Dancing Queen ABBA", SpotifyApi.DEFAULT_SEARCH_HASH ), bearer!! )
        )
        val seed = SpotifyApi.pickSeed( "Dancing Queen", "ABBA", results )
        println( "seed: $seed" )
        assertTrue( "seed found", seed != null )

        val suggestions = SpotifyApi.parseExtend(
            post( SpotifyApi.EXTEND_URL, SpotifyApi.extendBody( listOf( seed!!.id ), listOf( seed.id ), 10 ), bearer )
        )
        println( "spotify suggested ${suggestions.size}" )
        assertTrue( "suggestions", suggestions.size >= 5 )

        val matched = suggestions.map { t ->
            val m = SpotifyRecommendations.matchOnYouTube( t )
            println( "  ${t.name} — ${t.artists.joinToString()} (${t.durationMs?.div( 1000 )}s) → " +
                ( m?.let { "${it.key} ${it.info?.name} — ${it.authors?.joinToString { a -> a.name.orEmpty() }} ${it.durationText}" } ?: "no match" ) )
            m
        }
        val hits = matched.count { it != null }
        println( "matched $hits/${suggestions.size}" )
        assertTrue( "most suggestions match on YouTube Music", hits * 2 >= suggestions.size )
    }

    /** Radio auto-fill relies on this: several seeds work, and a skip list brings only new songs. */
    @Test
    fun multiSeedAndSkipListGiveNewSongs() = runBlocking {
        val bearer = System.getenv( "SPOTIFY_BEARER" )
        assumeTrue( "SPOTIFY_BEARER not set", !bearer.isNullOrBlank() )

        val seeds = listOf( "Dancing Queen" to "ABBA", "Africa" to "Toto", "Take On Me" to "a-ha" ).mapNotNull { (title, artist) ->
            val results = SpotifyApi.parseSearch(
                post( SpotifyApi.SEARCH_URL, SpotifyApi.searchBody( "$title $artist", SpotifyApi.DEFAULT_SEARCH_HASH ), bearer!! )
            )
            SpotifyApi.pickSeed( title, artist, results )?.id
        }
        assertTrue( "all seeds found", seeds.size == 3 )

        val first = SpotifyApi.parseExtend(
            post( SpotifyApi.EXTEND_URL, SpotifyApi.extendBody( seeds, seeds, 25 ), bearer!! )
        ).map { it.id }
        val skip = seeds + first
        val refill = SpotifyApi.parseExtend(
            post( SpotifyApi.EXTEND_URL, SpotifyApi.extendBody( seeds, skip, 25 ), bearer )
        ).map { it.id }
        println( "first ${first.size}, refill ${refill.size}, overlap ${refill.intersect( skip.toSet() ).size}" )
        assertTrue( "first batch", first.size >= 20 )
        assertTrue( "refill batch", refill.size >= 20 )
        assertTrue( "refill skips earlier songs and seeds", refill.intersect( skip.toSet() ).isEmpty() )
    }
}
