package com.impostorlabs.streamingradio.playback

internal object StationLogoQuality {
    /**
     * Large artwork needs 512 original pixels along both axes.
     * Extra width cannot replace missing height, and scaling adds no source detail.
     */
    const val MIN_DIMENSION = 512

    fun accepts(width: Int, height: Int): Boolean =
        width >= MIN_DIMENSION && height >= MIN_DIMENSION
}
