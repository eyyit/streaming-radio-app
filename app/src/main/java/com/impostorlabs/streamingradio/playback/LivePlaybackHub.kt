/*
 * Copyright Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.playback

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

enum class ConnectionPhase {
    IDLE,
    CONNECTING,
    LIVE,
    RECOVERING,
    ERROR
}

enum class TuningStage {
    IDLE,
    TUNING,
    READY
}

data class PlaybackSessionState(
    val activeChannelId: String? = null,
    val announcement: ProgramAnnouncement? = null,
    val artworkUri: String? = null,
    val recordingMeta: TrackArtworkResolver.RecordingMeta? = null,
    val audioSpecs: DecodedAudioSpecs? = null,
    val artworkBusy: Boolean = false,
    val playbackRequested: Boolean = false,
    val audioAudible: Boolean = false,
    val tuningStage: TuningStage = TuningStage.IDLE,
    val playerPhase: ConnectionPhase = ConnectionPhase.IDLE,
    val recoveryActive: Boolean = false,
    val offline: Boolean = false,
    val permanentFailure: Boolean = false,
    val icyIntervalBytes: Int? = null,
    val icyBitrateBps: Int? = null,
    val tunedAtMs: Long = 0L,
    val readyAtMs: Long = 0L,
    val accumulatedAudibleMs: Long = 0L,
    val audibleSinceMs: Long? = null
) {
    val effectivePhase: ConnectionPhase
        get() = when {
            !playbackRequested -> ConnectionPhase.IDLE
            permanentFailure -> ConnectionPhase.ERROR
            offline -> ConnectionPhase.RECOVERING
            recoveryActive -> ConnectionPhase.RECOVERING
            else -> playerPhase
        }

    val isTuning: Boolean
        get() = playbackRequested && tuningStage == TuningStage.TUNING

    fun isArtworkPending(): Boolean =
        playbackRequested && (artworkBusy || tuningStage == TuningStage.TUNING)

    fun missingTrackNotice(nowMs: Long): String? {
        if (!playbackRequested || !audioAudible || announcement != null) {
            return null
        }
        if (readyAtMs <= 0L || nowMs < readyAtMs) {
            return null
        }

        val originMs = audibleSinceMs
        if (originMs != null && nowMs < originMs) {
            return null
        }

        return MissingTrackInfo.noticeIfMissing(
            playing = audibleDurationMs(nowMs) > missingTrackGraceMs(),
            hasTrackTitle = false,
            hasArtist = false
        )
    }

    private fun audibleDurationMs(nowMs: Long): Long {
        val completedMs = accumulatedAudibleMs.coerceAtLeast(0L)
        val originMs = audibleSinceMs ?: return completedMs
        if (!playbackRequested || !audioAudible || nowMs < originMs) {
            return completedMs
        }

        // Preserve signed subtraction before flooring and saturating addition.
        val elapsedMs = (nowMs - originMs).coerceAtLeast(0L)
        return completedMs + elapsedMs.coerceAtMost(Long.MAX_VALUE - completedMs)
    }

    private fun missingTrackGraceMs(): Long {
        val intervalBytes = icyIntervalBytes
        val bitrateBps = icyBitrateBps
        if (intervalBytes == null || intervalBytes <= 0 ||
            bitrateBps == null || bitrateBps <= 0
        ) {
            return MissingTrackInfoGrace.DEFAULT_GRACE_MS
        }

        val twoIntervalsMs = intervalBytes.toLong() * 16_000L / bitrateBps.toLong()
        return twoIntervalsMs.coerceIn(
            MissingTrackInfoGrace.DEFAULT_GRACE_MS,
            MissingTrackInfoGrace.MAX_GRACE_MS
        )
    }
}

sealed interface PlaybackSignal {
    data class ChannelSelected(
        val channelId: String?
    ) : PlaybackSignal

    data class AnnouncementReceived(
        val announcement: ProgramAnnouncement?
    ) : PlaybackSignal

    data class ArtworkUpdated(
        val uri: String?
    ) : PlaybackSignal

    data class RecordingMetaUpdated(
        val meta: TrackArtworkResolver.RecordingMeta?
    ) : PlaybackSignal

    data class AudioSpecsUpdated(
        val specs: DecodedAudioSpecs?
    ) : PlaybackSignal

    data class ArtworkLoadingChanged(
        val busy: Boolean
    ) : PlaybackSignal

    data class TransportUpdated(
        val requested: Boolean,
        val audible: Boolean,
        val phase: ConnectionPhase
    ) : PlaybackSignal

    data class RecoveryUpdated(
        val recovering: Boolean,
        val offline: Boolean,
        val permanentFailure: Boolean
    ) : PlaybackSignal

    data class TuningStageUpdated(
        val stage: TuningStage
    ) : PlaybackSignal

    data class IcyTimingUpdated(
        val intervalBytes: Int?,
        val bitrateBps: Int?
    ) : PlaybackSignal

    object ClearAll : PlaybackSignal
}

class PlaybackSessionStore(
    private val clockMs: () -> Long = SystemClock::elapsedRealtime
) {
    private val mutableSession = MutableStateFlow(PlaybackSessionState())

    val session: StateFlow<PlaybackSessionState> = mutableSession.asStateFlow()

    fun dispatch(signal: PlaybackSignal): PlaybackSessionState =
        mutableSession.updateAndGet { current ->
            reduce(current, signal, clockMs())
        }

    fun reduce(
        current: PlaybackSessionState,
        signal: PlaybackSignal,
        nowMs: Long
    ): PlaybackSessionState = when (signal) {
        is PlaybackSignal.ChannelSelected ->
            selectChannel(current, signal.channelId, nowMs)

        is PlaybackSignal.AnnouncementReceived ->
            current.copy(announcement = signal.announcement)

        is PlaybackSignal.ArtworkUpdated ->
            current.copy(artworkUri = signal.uri)

        is PlaybackSignal.RecordingMetaUpdated ->
            current.copy(recordingMeta = signal.meta)

        is PlaybackSignal.AudioSpecsUpdated ->
            current.copy(audioSpecs = signal.specs)

        is PlaybackSignal.ArtworkLoadingChanged ->
            current.copy(artworkBusy = signal.busy)

        is PlaybackSignal.TransportUpdated ->
            updateTransport(current, signal, nowMs)

        is PlaybackSignal.RecoveryUpdated ->
            current.copy(
                recoveryActive = signal.recovering,
                offline = signal.offline,
                permanentFailure = signal.permanentFailure
            )

        is PlaybackSignal.TuningStageUpdated ->
            current.copy(tuningStage = signal.stage)

        is PlaybackSignal.IcyTimingUpdated ->
            current.copy(
                icyIntervalBytes = signal.intervalBytes,
                icyBitrateBps = signal.bitrateBps
            )

        PlaybackSignal.ClearAll -> PlaybackSessionState()
    }

    private fun selectChannel(
        current: PlaybackSessionState,
        channelId: String?,
        nowMs: Long
    ): PlaybackSessionState {
        if (channelId == current.activeChannelId) {
            return current
        }

        val shouldTune = current.playbackRequested && channelId != null
        return PlaybackSessionState(
            activeChannelId = channelId,
            playbackRequested = current.playbackRequested,
            tuningStage = if (shouldTune) TuningStage.TUNING else TuningStage.IDLE,
            playerPhase = if (shouldTune) {
                ConnectionPhase.CONNECTING
            } else {
                ConnectionPhase.IDLE
            },
            tunedAtMs = nowMs
        )
    }

    private fun updateTransport(
        current: PlaybackSessionState,
        signal: PlaybackSignal.TransportUpdated,
        nowMs: Long
    ): PlaybackSessionState {
        val previouslyAudible = current.playbackRequested && current.audioAudible
        val newlyAudible = signal.requested && signal.audible
        val enteringAudiblePlayback = newlyAudible && !previouslyAudible

        val accumulatedMs = when {
            !signal.requested -> 0L
            previouslyAudible && !newlyAudible -> closeAudibleInterval(current, nowMs)
            else -> current.accumulatedAudibleMs
        }

        val audibleOriginMs = when {
            !newlyAudible -> null
            previouslyAudible -> current.audibleSinceMs ?: nowMs
            else -> nowMs
        }

        val nextStage = when {
            !signal.requested -> TuningStage.IDLE
            enteringAudiblePlayback -> TuningStage.READY
            !current.playbackRequested && current.activeChannelId != null ->
                TuningStage.TUNING
            else -> current.tuningStage
        }

        val nextReadyAtMs = when {
            !signal.requested -> 0L
            enteringAudiblePlayback && current.readyAtMs == 0L -> nowMs
            else -> current.readyAtMs
        }

        return current.copy(
            playbackRequested = signal.requested,
            audioAudible = signal.audible,
            playerPhase = signal.phase,
            tuningStage = nextStage,
            readyAtMs = nextReadyAtMs,
            artworkBusy = if (signal.requested) current.artworkBusy else false,
            accumulatedAudibleMs = accumulatedMs,
            audibleSinceMs = audibleOriginMs
        )
    }

    private fun closeAudibleInterval(
        current: PlaybackSessionState,
        nowMs: Long
    ): Long {
        val completedMs = current.accumulatedAudibleMs.coerceAtLeast(0L)
        val originMs = current.audibleSinceMs ?: return completedMs
        if (!current.playbackRequested || !current.audioAudible || nowMs < originMs) {
            return completedMs
        }

        // Preserve signed subtraction before flooring and saturating addition.
        val elapsedMs = (nowMs - originMs).coerceAtLeast(0L)
        return completedMs + elapsedMs.coerceAtMost(Long.MAX_VALUE - completedMs)
    }
}

object LivePlaybackHub {
    private val store = PlaybackSessionStore()

    val session: StateFlow<PlaybackSessionState> = store.session

    fun dispatch(signal: PlaybackSignal): PlaybackSessionState =
        store.dispatch(signal)

    fun snapshot(): PlaybackSessionState = session.value
}
