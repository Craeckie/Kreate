package app.kreate.android.spotify

import app.kreate.android.spotify.SpotifyApi.Candidate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Fixtures are trimmed real responses of the web-player endpoints (anonymous token, 2026-12-14). */
class SpotifyApiTest {

    private val searchResponse = """{"data": {"searchV2": {"tracksV2": {"items": [{"item": {"__typename": "TrackResponseWrapper", "data": {"__typename": "Track", "id": "0GjEhVFGZW8afUYGChu3Rr", "name": "Dancing Queen", "uri": "spotify:track:0GjEhVFGZW8afUYGChu3Rr", "artists": {"items": [{"profile": {"name": "ABBA"}, "uri": "spotify:artist:0LcJLqbBmaGUft1e9Mm8HV"}]}, "duration": {"totalMilliseconds": 230400}}}}, {"item": {"__typename": "TrackResponseWrapper", "data": {"__typename": "Track", "id": "50oQWchXLAcLi59w9WSlAJ", "name": "Dancing Queen", "uri": "spotify:track:50oQWchXLAcLi59w9WSlAJ", "artists": {"items": [{"profile": {"name": "ABBA"}, "uri": "spotify:artist:0LcJLqbBmaGUft1e9Mm8HV"}]}, "duration": {"totalMilliseconds": 231843}}}}], "totalCount": 2}}}}"""

    private val extendResponse = """{"recommendedTracks": [{"id": "1NHWG8zxSEypSRF3UufrnO", "originalId": "spotify:track:1NHWG8zxSEypSRF3UufrnO", "name": "Don't Stop Me Now", "artists": [{"id": "1dfeR4HaWDbWqFHLkxsg1d", "name": "Queen"}], "album": {"id": "1yzF0wUwJFgtkkXmKNe5BE", "name": "Jazz"}, "duration": 209391, "explicit": false, "popularity": 88, "score": 97.0}, {"id": "1KPuohcXPmJYQfdyg9zKmR", "originalId": "spotify:track:1KPuohcXPmJYQfdyg9zKmR", "name": "Another One Bites The Dust", "artists": [{"id": "1dfeR4HaWDbWqFHLkxsg1d", "name": "Queen"}], "album": {"id": "6l8tOdUItDC01Qmb91Lo8W", "name": "The Game"}, "duration": 214653, "explicit": false, "popularity": 87, "score": 97.0}]}"""

    @Test
    fun parsesSearch() {
        val tracks = SpotifyApi.parseSearch( searchResponse )
        assertEquals( 2, tracks.size )
        assertEquals( SpotifyTrack( "0GjEhVFGZW8afUYGChu3Rr", "Dancing Queen", listOf( "ABBA" ), 230400 ), tracks[0] )
    }

    @Test
    fun parsesExtend() {
        val tracks = SpotifyApi.parseExtend( extendResponse )
        assertEquals( listOf( "Don't Stop Me Now", "Another One Bites The Dust" ), tracks.map { it.name } )
        assertEquals( listOf( "Queen" ), tracks[0].artists )
        assertEquals( 209391L, tracks[0].durationMs )
    }

    @Test
    fun unexpectedShapesGiveEmptyLists() {
        assertEquals( emptyList<SpotifyTrack>(), SpotifyApi.parseSearch( """{"errors":[{"message":"x"}]}""" ) )
        assertEquals( emptyList<SpotifyTrack>(), SpotifyApi.parseExtend( """{}""" ) )
    }

    @Test
    fun bodiesCarrySeedsAndHash() {
        val extend = Json.parseToJsonElement( SpotifyApi.extendBody( listOf( "a" ), listOf( "a", "b" ), 20 ) ).jsonObject
        assertEquals( "", extend["playlistURI"]!!.jsonPrimitive.content )
        assertEquals( listOf( "a" ), extend["trackIDs"]!!.jsonArray.map { it.jsonPrimitive.content } )
        assertEquals( 2, extend["trackSkipIDs"]!!.jsonArray.size )

        val search = Json.parseToJsonElement( SpotifyApi.searchBody( "Dancing Queen ABBA", "h" ) ).jsonObject
        assertEquals( "searchTracks", search["operationName"]!!.jsonPrimitive.content )
        assertEquals( "Dancing Queen ABBA", search["variables"]!!.jsonObject["searchTerm"]!!.jsonPrimitive.content )
        assertEquals( "h", search["extensions"]!!.jsonObject["persistedQuery"]!!.jsonObject["sha256Hash"]!!.jsonPrimitive.content )
    }

    @Test
    fun cleanTitleDropsVersionSuffixAndFeat() {
        assertEquals( "Zombie", SpotifyApi.cleanTitle( "Zombie - 2025 Remastered" ) )
        assertEquals( "Under Pressure", SpotifyApi.cleanTitle( "Under Pressure (feat. David Bowie)" ) )
        assertEquals( "Creep", SpotifyApi.cleanTitle( "Creep" ) )
    }

    private val queen = SpotifyTrack( "1", "Don't Stop Me Now - Remastered 2011", listOf( "Queen" ), 209_391 )

    @Test
    fun picksTitleArtistAndDurationMatch() {
        val candidates = listOf(
            Candidate( "cover", "Don't Stop Me Now", listOf( "Some Cover Band" ), 209 ),
            Candidate( "live", "Don't Stop Me Now (Live)", listOf( "Queen" ), 260 ),
            Candidate( "orig", "Don't Stop Me Now", listOf( "Queen" ), 210 ),
        )
        assertEquals( "orig", SpotifyApi.pickMatch( queen, candidates )?.key )
    }

    @Test
    fun rejectsWhenNothingCredible() {
        val candidates = listOf(
            Candidate( "a", "Bohemian Rhapsody", listOf( "Queen" ), 355 ),
            Candidate( "b", "Don't Stop Me Now", listOf( "Cover Band" ), 209 ),
        )
        assertNull( SpotifyApi.pickMatch( queen, candidates ) )
    }

    @Test
    fun unknownDurationIsNotHeldAgainstACandidate() {
        val candidates = listOf( Candidate( "x", "Don't Stop Me Now", listOf( "Queen" ), null ) )
        assertEquals( "x", SpotifyApi.pickMatch( queen, candidates )?.key )
    }

    @Test
    fun seedPrefersArtistMatch() {
        val results = listOf(
            SpotifyTrack( "cover", "Dancing Queen", listOf( "Cast of Mamma Mia" ), 230_000 ),
            SpotifyTrack( "abba", "Dancing Queen", listOf( "ABBA" ), 230_400 ),
        )
        assertEquals( "abba", SpotifyApi.pickSeed( "Dancing Queen", "ABBA", results )?.id )
        assertEquals( "cover", SpotifyApi.pickSeed( "Dancing Queen", "Unknown", results )?.id )
        assertNull( SpotifyApi.pickSeed( "Something Else", "ABBA", results ) )
    }
}
