package com.impostorlabs.streamingradio.playback

import org.junit.Assert.*
import org.junit.Test

class AudioWaitLabelTest {
    private val label = AudioWaitLabel()

    private fun text(
        time: Long,
        station: String? = "a",
        wants: Boolean = true,
        playing: Boolean = false,
        suppressed: Boolean = false,
        status: ConnectionPhase = ConnectionPhase.LIVE,
        offline: Boolean = false,
        permanentFailure: Boolean = false
    ) = label.text(
        stationId = station,
        wantsToPlay = wants,
        playing = playing,
        suppressed = suppressed,
        status = status,
        nowMs = time,
        offline = offline,
        permanentFailure = permanentFailure
    )

    @Test fun startupDebouncesThenClearsImmediatelyWhenAudioPlays() {
        assertNull(text(0))
        assertNull(text(399))
        assertEquals("Starting audio…", text(400))
        assertNull(text(401, playing = true))
    }

    @Test fun rebufferHasLongerEntryGraceAndPauseCancelsIt() {
        assertNull(text(0, playing = true))
        assertNull(text(100))
        assertNull(text(799))
        assertEquals("Buffering audio…", text(800))
        assertNull(text(801, wants = false))
        assertNull(text(900))
        assertEquals("Starting audio…", text(1300))
    }

    @Test fun newStationStartsFreshInsteadOfInheritingOldStationHistory() {
        text(0, playing = true)
        assertNull(text(100, station = "b"))
        assertEquals("Starting audio…", text(500, station = "b"))
        assertNull(text(501, station = null))
    }

    @Test fun onlyConfirmedNetworkStateNamesNetworkAndPlayingWins() {
        assertNull(text(0, status = ConnectionPhase.RECOVERING, offline = true))
        assertEquals(
            "Waiting for network…",
            text(400, status = ConnectionPhase.RECOVERING, offline = true)
        )
        assertEquals("Reconnecting…", text(401, status = ConnectionPhase.RECOVERING))
        assertNull(
            text(402, playing = true, status = ConnectionPhase.RECOVERING, offline = true)
        )
    }

    @Test fun suppressionIsNotReportedAsBufferingAndRestartsGrace() {
        text(0)
        assertNull(text(1000, suppressed = true))
        assertNull(text(1001))
        assertEquals("Starting audio…", text(1401))
    }

    @Test fun terminalFailureIsNotAnEndlessLoadingMessage() {
        assertEquals("Station unavailable", text(0, status = ConnectionPhase.ERROR))
        assertNull(text(1, wants = false, status = ConnectionPhase.ERROR))
    }

    @Test fun permanentFailureFlagIsImmediateAndPlayingClearsIt() {
        assertEquals("Station unavailable", text(0, permanentFailure = true))
        assertNull(text(1, playing = true, permanentFailure = true))
        assertNull(text(2, wants = false, permanentFailure = true))
    }

    @Test fun confirmedOfflineStateTakesPrecedenceOverFailureAfterGrace() {
        assertNull(
            text(0, status = ConnectionPhase.ERROR, offline = true, permanentFailure = true)
        )
        assertEquals(
            "Waiting for network…",
            text(400, status = ConnectionPhase.ERROR, offline = true, permanentFailure = true)
        )
    }
}
