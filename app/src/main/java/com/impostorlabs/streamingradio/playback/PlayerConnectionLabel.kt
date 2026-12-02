package com.impostorlabs.streamingradio.playback

/**
 * Connection wording follows the service's announced phase without starting another timer.
 * A short audio refill that still reports LIVE stays quiet here. The service decides when
 * a sustained interruption becomes CONNECTING or RECOVERING; stopping listening or hearing
 * audio clears this label immediately.
 */
object PlayerConnectionLabel {
    private data class ListeningIntent(
        val playbackRequested: Boolean,
        val audioAudible: Boolean
    ) {
        val needsConnectionNotice: Boolean
            get() = playbackRequested && !audioAudible
    }

    private enum class Notice(val label: String?) {
        NONE(null),
        NETWORK_WAIT("Waiting for network…"),
        UNAVAILABLE("Station unavailable"),
        INITIAL_CONNECTION("Connecting…"),
        RECONNECTION("Reconnecting…")
    }

    fun text(
        status: ConnectionPhase,
        wantsToPlay: Boolean,
        playing: Boolean,
        offline: Boolean = false,
        permanentFailure: Boolean = false
    ): String? = selectNotice(
        phase = status,
        listening = ListeningIntent(
            playbackRequested = wantsToPlay,
            audioAudible = playing
        ),
        networkUnavailable = offline,
        stationFailed = permanentFailure
    ).label

    private fun selectNotice(
        phase: ConnectionPhase,
        listening: ListeningIntent,
        networkUnavailable: Boolean,
        stationFailed: Boolean
    ): Notice = when {
        !listening.needsConnectionNotice -> Notice.NONE
        networkUnavailable -> Notice.NETWORK_WAIT
        stationFailed -> Notice.UNAVAILABLE
        else -> when (phase) {
            ConnectionPhase.CONNECTING -> Notice.INITIAL_CONNECTION
            ConnectionPhase.RECOVERING -> Notice.RECONNECTION
            ConnectionPhase.ERROR -> Notice.UNAVAILABLE
            ConnectionPhase.IDLE, ConnectionPhase.LIVE -> Notice.NONE
        }
    }
}
