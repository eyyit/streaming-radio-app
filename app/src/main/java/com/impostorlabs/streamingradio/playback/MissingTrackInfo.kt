package com.impostorlabs.streamingradio.playback

object MissingTrackInfo {
    fun noticeIfMissing(
        playing: Boolean,
        hasTrackTitle: Boolean,
        hasArtist: Boolean
    ): String? {
        if (!playing || hasTrackTitle || hasArtist) return null
        return "No track info received"
    }

    fun text(
        playing: Boolean,
        hasTrackTitle: Boolean,
        hasArtist: Boolean
    ): String? = noticeIfMissing(
        playing = playing,
        hasTrackTitle = hasTrackTitle,
        hasArtist = hasArtist
    )
}
