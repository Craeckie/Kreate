package app.kreate.android.service.player

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Puts [replacement] wherever the song [deadId] sits in the queue by now: a rematch can take
 * long enough for the user to have moved on. Returns `true` if it was the current song, which
 * the caller then has to start.
 */
internal fun Player.replaceDeadSong( deadId: String, replacement: MediaItem ): Boolean {
    var wasCurrent = false
    for( index in 0 until mediaItemCount ) {
        if( getMediaItemAt( index ).mediaId != deadId ) continue

        if( index == currentMediaItemIndex ) wasCurrent = true
        replaceMediaItem( index, replacement )
    }

    return wasCurrent
}

/** Rematches which are still searching, so the UI can hold back its error until they gave up. */
object PendingRematches {

    private val running = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun start( songId: String ) {
        running[songId] = CompletableDeferred()
    }

    /** [found] if the song was replaced, or the user is being asked which replacement to take. */
    fun finish( songId: String, found: Boolean ) {
        running.remove( songId )?.complete( found )
    }

    /** Waits for a running rematch of [songId]. `true` if there is none or it found nothing. */
    suspend fun gaveUp( songId: String? ): Boolean = songId?.let { running[it] }?.await() != true
}
