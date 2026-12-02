package com.impostorlabs.streamingradio.playback

import org.junit.Assert.*
import org.junit.Test

class PlayerConnectionLabelTest {
    @Test fun briefRefillDoesNotFlash() {
        assertNull(PlayerConnectionLabel.text(ConnectionPhase.LIVE, true, false))
    }

    @Test fun idleHasNoConnectionWarning() {
        assertNull(PlayerConnectionLabel.text(ConnectionPhase.IDLE, true, false))
    }

    @Test fun serviceAnnouncedConnectionIsVisible() {
        assertEquals(
            "Connecting…",
            PlayerConnectionLabel.text(ConnectionPhase.CONNECTING, true, false)
        )
    }

    @Test fun pausedBufferDoesNotSayConnecting() {
        assertNull(PlayerConnectionLabel.text(ConnectionPhase.CONNECTING, false, false))
    }

    @Test fun audiblePlaybackHasNoConnectionWarning() {
        assertNull(PlayerConnectionLabel.text(ConnectionPhase.CONNECTING, true, true))
    }

    @Test fun networkRecoveryHasDistinctLabels() {
        assertEquals(
            "Waiting for network…",
            PlayerConnectionLabel.text(
                ConnectionPhase.RECOVERING, true, false, offline = true
            )
        )
        assertEquals(
            "Reconnecting…",
            PlayerConnectionLabel.text(ConnectionPhase.RECOVERING, true, false)
        )
    }

    @Test fun terminalFailureUsesEitherPhaseOrExplicitFlag() {
        assertEquals(
            "Station unavailable",
            PlayerConnectionLabel.text(ConnectionPhase.ERROR, true, false)
        )
        assertEquals(
            "Station unavailable",
            PlayerConnectionLabel.text(
                ConnectionPhase.LIVE, true, false, permanentFailure = true
            )
        )
    }

    @Test fun offlineTakesPrecedenceOverFailureButPauseAndPlayingClearWarnings() {
        assertEquals(
            "Waiting for network…",
            PlayerConnectionLabel.text(
                ConnectionPhase.ERROR, true, false,
                offline = true, permanentFailure = true
            )
        )
        assertNull(
            PlayerConnectionLabel.text(
                ConnectionPhase.ERROR, false, false,
                offline = true, permanentFailure = true
            )
        )
        assertNull(
            PlayerConnectionLabel.text(
                ConnectionPhase.ERROR, true, true,
                offline = true, permanentFailure = true
            )
        )
    }
}
