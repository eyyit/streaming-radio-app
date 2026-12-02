package com.impostorlabs.streamingradio.playback

/** Measures missing-information grace using audible time and a monotonic clock. */
class MissingTrackInfoGrace {
    private data class ListeningPeriod(
        val channelId: String? = null,
        val lastObservationMs: Long = 0L,
        val settledAudibleMs: Long = 0L,
        val countingAudibleTime: Boolean = false,
        val requiredAudibleMs: Long = DEFAULT_GRACE_MS
    ) {
        fun audibleTimeAt(nowMs: Long): Long {
            if (!countingAudibleTime) return settledAudibleMs

            val elapsedAudibleMs =
                (nowMs - lastObservationMs).coerceIn(0L, MAX_GRACE_MS)
            return (settledAudibleMs + elapsedAudibleMs).coerceAtMost(MAX_GRACE_MS)
        }
    }

    private var listeningPeriod = ListeningPeriod()

    fun reset() {
        listeningPeriod = ListeningPeriod()
    }

    fun setIcyHeaders(metadataIntervalBytes: Long, bitrateBitsPerSecond: Long) {
        listeningPeriod = listeningPeriod.copy(
            requiredAudibleMs = graceMs(metadataIntervalBytes, bitrateBitsPerSecond)
        )
    }

    fun update(
        stationId: String?,
        playing: Boolean,
        hasTrackTitle: Boolean,
        hasArtist: Boolean,
        nowMs: Long
    ) {
        val currentPeriod = listeningPeriod.takeIf { it.channelId == stationId }
            ?: ListeningPeriod(channelId = stationId)
        val missingInformation = !hasTrackTitle && !hasArtist
        val hasMissingChannel = stationId != null && missingInformation

        listeningPeriod = currentPeriod.copy(
            lastObservationMs = nowMs,
            settledAudibleMs = if (hasMissingChannel) {
                currentPeriod.audibleTimeAt(nowMs)
            } else {
                0L
            },
            countingAudibleTime = hasMissingChannel && playing
        )
    }

    fun text(nowMs: Long): String? {
        val currentPeriod = listeningPeriod
        if (!currentPeriod.countingAudibleTime) return null
        if (currentPeriod.audibleTimeAt(nowMs) < currentPeriod.requiredAudibleMs) {
            return null
        }

        return MissingTrackInfo.noticeIfMissing(
            playing = true,
            hasTrackTitle = false,
            hasArtist = false
        )
    }

    companion object {
        const val DEFAULT_GRACE_MS = 30_000L
        const val MAX_GRACE_MS = 300_000L

        /**
         * Wait for two ICY intervals, rounding fractional milliseconds upward.
         * Positive Int-sized headers keep conversion arithmetic within Long bounds.
         * The resulting delay stays between 30 seconds and five minutes.
         */
        fun graceMs(metadataIntervalBytes: Long, bitrateBitsPerSecond: Long): Long {
            val validHeaderRange = 1L..Int.MAX_VALUE.toLong()
            if (metadataIntervalBytes !in validHeaderRange ||
                bitrateBitsPerSecond !in validHeaderRange
            ) {
                return DEFAULT_GRACE_MS
            }

            val twoIntervalsInBitMillis = metadataIntervalBytes * 16_000L
            val roundedDelayMs =
                (twoIntervalsInBitMillis + bitrateBitsPerSecond - 1L) /
                    bitrateBitsPerSecond

            return roundedDelayMs.coerceIn(DEFAULT_GRACE_MS, MAX_GRACE_MS)
        }
    }
}
