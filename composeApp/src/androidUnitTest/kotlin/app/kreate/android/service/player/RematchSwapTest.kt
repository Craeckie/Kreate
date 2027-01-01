package app.kreate.android.service.player

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RematchSwapTest {

    private val player = ExoPlayer.Builder( ApplicationProvider.getApplicationContext() ).build()

    private fun song( id: String ) = MediaItem.Builder().setMediaId( id ).setUri( "https://song.invalid/$id" ).build()

    private fun queue( vararg ids: String, current: Int ) {
        player.setMediaItems( ids.map( ::song ) )
        player.seekToDefaultPosition( current )
    }

    private val queued: List<String>
        get() = (0 until player.mediaItemCount).map { player.getMediaItemAt( it ).mediaId }

    private val current: String?
        get() = player.currentMediaItem?.mediaId

    @After
    fun tearDown() = player.release()

    @Test
    fun `the current dead song is replaced and has to be started`() {
        queue( "a", "dead", "c", current = 1 )

        assertTrue( player.replaceDeadSong( "dead", song( "new" ) ) )
        assertEquals( listOf( "a", "new", "c" ), queued )
        assertEquals( "new", current )
    }

    @Test
    fun `the song picked in the meantime keeps playing`() {
        queue( "dead", "b", "c", current = 2 )

        assertFalse( player.replaceDeadSong( "dead", song( "new" ) ) )
        assertEquals( listOf( "new", "b", "c" ), queued )
        assertEquals( "c", current )
    }

    @Test
    fun `a dead song which left the queue changes nothing`() {
        queue( "a", "b", current = 1 )

        assertFalse( player.replaceDeadSong( "dead", song( "new" ) ) )
        assertEquals( listOf( "a", "b" ), queued )
        assertEquals( "b", current )
    }

    @Test
    fun `a running rematch holds the error back until it gives up`() = runBlocking {
        PendingRematches.start( "dead" )
        val gaveUp = async( start = CoroutineStart.UNDISPATCHED ) { PendingRematches.gaveUp( "dead" ) }
        assertFalse( gaveUp.isCompleted )

        PendingRematches.finish( "dead", found = false )
        assertTrue( gaveUp.await() )
    }

    @Test
    fun `a rematch which finds the song leaves nothing to report`() = runBlocking {
        PendingRematches.start( "dead" )
        val gaveUp = async( start = CoroutineStart.UNDISPATCHED ) { PendingRematches.gaveUp( "dead" ) }

        PendingRematches.finish( "dead", found = true )
        assertFalse( gaveUp.await() )
    }

    @Test
    fun `without a running rematch the error is reported at once`() = runBlocking {
        assertTrue( PendingRematches.gaveUp( "other" ) )
        assertTrue( PendingRematches.gaveUp( null ) )
    }
}
