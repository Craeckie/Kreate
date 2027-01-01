package app.kreate.android.spotify

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import it.fast4x.innertube.Innertube
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackMatchingTest {

    private fun blocked(): Nothing = throw SearchBlockedException( IOException( "HTTP 403" ) )

    @Test
    fun `everything is tried when searches work`() = runBlocking {
        val matches = matchInOrder( (1..10).toList(), 4, 60_000 ) { i -> "song$i".takeIf { i % 3 != 0 } }

        assertEquals( (1..10).toList(), matches.tried )
        assertEquals( listOf( "song1", "song2", "song4", "song5", "song7", "song8", "song10" ), matches.found )
    }

    @Test
    fun `a blocked search ends the matching and keeps what was found`() = runBlocking {
        val asked = AtomicInteger()
        val matches = matchInOrder( (1..25).toList(), 4, 60_000 ) { i ->
            asked.incrementAndGet()
            if( i == 6 ) blocked()
            "song$i"
        }

        assertEquals( listOf( 1, 2, 3, 4, 5 ), matches.tried )
        assertEquals( listOf( "song1", "song2", "song3", "song4", "song5" ), matches.found )
        assertTrue( asked.get() <= 8 )
    }

    @Test
    fun `a search cut off by the block is not counted as tried`() = runBlocking {
        val matches = matchInOrder( listOf( 1, 2, 3 ), 3, 60_000 ) { i ->
            when( i ) {
                1 -> "song1"
                // Like the search call, which turns its cancellation into "no result"
                2 -> try { awaitCancellation() } catch( e: CancellationException ) { null }
                else -> blocked()
            }
        }

        assertEquals( listOf( 1 ), matches.tried )
    }

    @Test( expected = SearchBlockedException::class )
    fun `a block with nothing found is an error`(): Unit = runBlocking {
        matchInOrder( (1..25).toList(), 4, 60_000 ) { _: Int -> blocked() as String? }
    }

    @Test
    fun `slow searches end with what was found in time`() = runBlocking {
        val matches = matchInOrder( (1..8).toList(), 4, 500 ) { i ->
            if( i > 2 ) awaitCancellation()
            "song$i"
        }

        assertEquals( listOf( "song1", "song2" ), matches.found )
        assertEquals( listOf( 1, 2 ), matches.tried )
    }

    /** Must not be a cancellation, which would stop the radio instead of falling back. */
    @Test
    fun `slow searches with nothing found are an error`() = runBlocking {
        var fellBack: Throwable? = null
        val source = RecommendationProvider.route(
            spotifySelected = true,
            spotify = {
                matchInOrder( listOf( 1 ), 4, 100 ) { _: Int -> awaitCancellation() as String? }
                "spotify"
            },
            onFallback = { fellBack = it },
            youtube = { "youtube" }
        )

        assertEquals( "youtube", source )
        assertTrue( fellBack is IOException )
    }

    /** One answer for every request, as the search endpoint would give it. No [status] never answers. */
    private fun <T> searching( status: Int?, type: String, body: String, block: suspend () -> T ): T {
        val server = ServerSocket( 0, 50, InetAddress.getByName( "127.0.0.1" ) )
        thread( isDaemon = true ) {
            while( true ) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread( isDaemon = true ) {
                    runCatching {
                        socket.use {
                            val input = it.getInputStream().bufferedReader()
                            var length = 0
                            while( true ) {
                                val header = input.readLine()
                                if( header.isNullOrEmpty() ) break
                                if( header.startsWith( "Content-Length:", true ) )
                                    length = header.substringAfter( ':' ).trim().toInt()
                            }
                            repeat( length ) { input.read() }
                            if( status == null ) Thread.sleep( 60_000 )
                            it.getOutputStream().write( "HTTP/1.1 $status X\r\nContent-Type: $type\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray() )
                            it.getOutputStream().flush()
                        }
                    }
                }
            }
        }
        Innertube.client = HttpClient( OkHttp ) {
            expectSuccess = true
            install( ContentNegotiation ) { json( Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true } ) }
            defaultRequest {
                url( "http://127.0.0.1:${server.localPort}/" )
                contentType( ContentType.Application.Json )
            }
        }
        return try {
            runBlocking { block() }
        } finally {
            Innertube.client.close()
            server.close()
        }
    }

    private val track = SpotifyTrack( "id", "Song", listOf( "Artist" ), 200_000 )

    @Test( expected = SearchBlockedException::class )
    fun `Google's block page is not a song which wasn't found`(): Unit =
        searching( 403, "text/html; charset=UTF-8", "<html>We're sorry</html>" ) {
            SpotifyRecommendations.matchOnYouTube( track )
        }

    @Test
    fun `other refusals are just no result`() {
        searching( 403, "application/json", "{}" ) {
            assertEquals( null, SpotifyRecommendations.matchOnYouTube( track ) )
        }
        searching( 500, "text/html", "<html></html>" ) {
            assertEquals( null, SpotifyRecommendations.matchOnYouTube( track ) )
        }
    }

    @Test( timeout = 30_000 )
    fun `the time limit cuts off a search which hangs`() {
        searching( null, "", "" ) {
            val error = runCatching {
                matchInOrder( listOf( track ), 4, 500 ) { SpotifyRecommendations.matchOnYouTube( it ) }
            }.exceptionOrNull()

            assertTrue( "$error", error is IOException && error !is SearchBlockedException )
        }
    }
}
