package com.impostorlabs.streamingradio.playback

/** Waiting messages have an entry delay; playback and pause clear them immediately. */
class AudioWaitLabel {
    private var selectedStationId: String? = null
    private var heardAudio = false
    private var waitStartedAtMs: Long? = null

    fun text(
        stationId: String?,
        wantsToPlay: Boolean,
        playing: Boolean,
        suppressed: Boolean,
        status: ConnectionPhase,
        nowMs: Long,
        offline: Boolean = false,
        permanentFailure: Boolean = false,
    ): String? {
        if (selectedStationId != stationId) {
            selectedStationId = stationId
            resetListeningHistory()
        }

        val state = noticeState(
            listeningRequested = stationId != null && wantsToPlay,
            audioAudible = playing,
            outputSuppressed = suppressed,
            connectionPhase = status,
            networkOffline = offline,
            terminalFailure = permanentFailure
        )

        return when (state) {
            NoticeState.STOPPED -> {
                resetListeningHistory()
                null
            }

            NoticeState.AUDIBLE -> {
                heardAudio = true
                waitStartedAtMs = null
                null
            }

            NoticeState.SUPPRESSED -> {
                waitStartedAtMs = null
                null
            }

            NoticeState.UNAVAILABLE -> "Station unavailable"

            NoticeState.NETWORK_WAIT,
            NoticeState.RECONNECTING,
            NoticeState.AUDIO_WAIT -> delayedNotice(state, nowMs)
        }
    }

    private fun resetListeningHistory() {
        heardAudio = false
        waitStartedAtMs = null
    }

    private fun delayedNotice(state: NoticeState, nowMs: Long): String? {
        val entryTimeMs = waitStartedAtMs ?: nowMs
        waitStartedAtMs = entryTimeMs

        val entryDelayMs = if (heardAudio) 700L else 400L
        if (nowMs - entryTimeMs < entryDelayMs) return null

        return when (state) {
            NoticeState.NETWORK_WAIT -> "Waiting for network…"
            NoticeState.RECONNECTING -> "Reconnecting…"
            NoticeState.AUDIO_WAIT ->
                if (heardAudio) "Buffering audio…" else "Starting audio…"
            else -> null
        }
    }

    private fun noticeState(
        listeningRequested: Boolean,
        audioAudible: Boolean,
        outputSuppressed: Boolean,
        connectionPhase: ConnectionPhase,
        networkOffline: Boolean,
        terminalFailure: Boolean
    ): NoticeState = when {
        !listeningRequested -> NoticeState.STOPPED
        audioAudible -> NoticeState.AUDIBLE
        outputSuppressed -> NoticeState.SUPPRESSED
        networkOffline -> NoticeState.NETWORK_WAIT
        terminalFailure || connectionPhase == ConnectionPhase.ERROR ->
            NoticeState.UNAVAILABLE
        connectionPhase == ConnectionPhase.RECOVERING -> NoticeState.RECONNECTING
        else -> NoticeState.AUDIO_WAIT
    }

    private enum class NoticeState {
        STOPPED,
        AUDIBLE,
        SUPPRESSED,
        UNAVAILABLE,
        NETWORK_WAIT,
        RECONNECTING,
        AUDIO_WAIT
    }
}
