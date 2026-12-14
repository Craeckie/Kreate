package app.kreate.android.spotify

import androidx.annotation.StringRes
import app.kreate.android.R
import me.knighthat.enums.TextView

/** Where radio and the smart recommendations in local playlists get their songs from. */
enum class RecommendationSource( @field:StringRes override val androidTextId: Int ) : TextView {

    YOUTUBE_MUSIC( R.string.recommendation_source_youtube_music ),

    SPOTIFY( R.string.recommendation_source_spotify );
}
