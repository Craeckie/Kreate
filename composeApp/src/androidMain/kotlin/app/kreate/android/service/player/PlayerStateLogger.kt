package app.kreate.android.service.player

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import co.touchlab.kermit.Logger

/**
 * Writes what the player does into the log, to explain playback which stops without an error:
 * a stalled load, a pause from outside and an ended queue look the same to the user.
 */
internal class PlayerStateLogger( private val player: Player ) : Player.Listener {

    private val logger = Logger.withTag( "PlayerState" )

    override fun onPlaybackStateChanged( playbackState: Int ) = log(
        "state " + when( playbackState ) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "$playbackState"
        }
    )

    override fun onPlayWhenReadyChanged( playWhenReady: Boolean, reason: Int ) = log(
        "playWhenReady=$playWhenReady, " + when( reason ) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "requested"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio focus lost"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "audio output gone"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end of item"
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed too long"
            else -> "reason $reason"
        }
    )

    override fun onPlaybackSuppressionReasonChanged( playbackSuppressionReason: Int ) =
        log( "suppression reason $playbackSuppressionReason" )

    override fun onMediaItemTransition( mediaItem: MediaItem?, reason: Int ) = log(
        "transition, " + when( reason ) {
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeat"
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "auto"
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "seek"
            Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "queue changed"
            else -> "reason $reason"
        }
    )

    // Info: release builds drop anything below
    private fun log( what: String ) = logger.i {
        "$what: ${player.currentMediaItem?.mediaId} at ${player.currentPosition} ms, ${player.totalBufferedDuration} ms buffered"
    }
}
