package app.kreate.android.spotify

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RecommendationProviderTest {

    private val fallbacks = mutableListOf<Throwable?>()

    private fun route( selected: Boolean, spotify: suspend () -> String? ): String = runBlocking {
        RecommendationProvider.route(
            spotifySelected = selected,
            spotify = spotify,
            onFallback = { fallbacks += it },
            youtube = { "youtube" }
        )
    }

    @Test
    fun youtubeSelectedNeverAsksSpotify() {
        var asked = false
        assertEquals( "youtube", route( false ) { asked = true; "spotify" } )
        assertTrue( !asked )
        assertTrue( fallbacks.isEmpty() )
    }

    @Test
    fun spotifySelectedUsesSpotify() {
        assertEquals( "spotify", route( true ) { "spotify" } )
        assertTrue( fallbacks.isEmpty() )
    }

    @Test
    fun spotifyErrorFallsBackToYoutube() {
        val err = IOException( "Spotify: HTTP 412" )
        assertEquals( "youtube", route( true ) { throw err } )
        assertEquals( listOf<Throwable?>( err ), fallbacks )
    }

    @Test
    fun nothingMatchedFallsBackToYoutube() {
        assertEquals( "youtube", route( true ) { null } )
        assertEquals( listOf<Throwable?>( null ), fallbacks )
    }

    @Test( expected = CancellationException::class )
    fun cancellationIsNotAFallback() {
        try {
            route( true ) { throw CancellationException( "radio stopped" ) }
        } finally {
            assertTrue( fallbacks.isEmpty() )
        }
    }

    @Test
    fun radioRefillsSkipWhatTheRadioAlreadyBrought() {
        val memory = RecommendationProvider.RadioMemory()
        assertEquals( emptyList<String>(), memory.skipFor( "seed" ) )
        memory.record( "seed", listOf( "yt1", "yt2" ), listOf( "sp1", "sp2", "sp3" ) )

        // Auto-fill re-runs the radio from a song the radio brought: keep skipping.
        assertEquals( listOf( "sp1", "sp2", "sp3" ), memory.skipFor( "yt2" ) )
        memory.record( "yt2", listOf( "yt3" ), listOf( "sp4" ) )
        assertEquals( listOf( "sp1", "sp2", "sp3", "sp4" ), memory.skipFor( "yt3" ) )
        // The original seed again (radio restarted on it) also continues.
        assertEquals( 4, memory.skipFor( "seed" ).size )
    }

    @Test
    fun aRadioOnAnUnrelatedSongStartsOver() {
        val memory = RecommendationProvider.RadioMemory()
        memory.skipFor( "seed" )
        memory.record( "seed", listOf( "yt1" ), listOf( "sp1" ) )
        assertEquals( emptyList<String>(), memory.skipFor( "other" ) )
        // ... and the old radio's songs no longer count as continuing.
        assertEquals( emptyList<String>(), memory.skipFor( "yt1" ) )
    }

    @Test
    fun skipListIsCapped() {
        val memory = RecommendationProvider.RadioMemory( maxSkip = 3 )
        memory.skipFor( "seed" )
        memory.record( "seed", emptyList(), listOf( "a", "b", "c", "d", "e" ) )
        assertEquals( listOf( "c", "d", "e" ), memory.skipFor( "seed" ) )
    }

    @Test
    fun playlistAsksForHalfAgainWithinBounds() {
        assertEquals( 10, RecommendationProvider.playlistRequestSize( 5 ) )
        assertEquals( 15, RecommendationProvider.playlistRequestSize( 10 ) )
        assertEquals( 30, RecommendationProvider.playlistRequestSize( 20 ) )
        assertEquals( 50, RecommendationProvider.playlistRequestSize( 100 ) )
    }

    @Test
    fun extendBodyCarriesSeveralSeedsAndTheSkipList() {
        val body = Json.parseToJsonElement(
            SpotifyApi.extendBody( listOf( "s1", "s2", "s3" ), listOf( "s1", "s2", "s3", "x1", "x2" ), 25 )
        ).jsonObject
        assertEquals( listOf( "s1", "s2", "s3" ), body["trackIDs"]!!.jsonArray.map { it.jsonPrimitive.content } )
        assertEquals( 5, body["trackSkipIDs"]!!.jsonArray.size )
        assertEquals( 25, body["numResults"]!!.jsonPrimitive.int )
    }
}
