package com.impostorlabs.streamingradio.playback

import androidx.media3.common.util.UnstableApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PlaybackStateBusTest {
    private var nowMs = 1_000L
    private lateinit var store: PlaybackSessionStore

    @Before
    fun setUp() {
        nowMs = 1_000L
        store = PlaybackSessionStore { nowMs }
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @After
    fun tearDown() {
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    private fun startPlayback(): PlaybackSessionState {
        store.dispatch(PlaybackSignal.ChannelSelected("harbor"))
        return store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
    }

    private fun populatedState() = PlaybackSessionState(
        activeChannelId = "harbor",
        announcement = ProgramAnnouncement.parse("Northbound - Afterglow"),
        artworkUri = "https://images.example/cover.jpg",
        recordingMeta = TrackArtworkResolver.RecordingMeta(
            coverUrl = "https://images.example/cover.jpg",
            releaseTitle = "Night Signals"
        ),
        audioSpecs = DecodedAudioSpecs(2, 48_000, 96, "AAC", "AAC-LC"),
        artworkBusy = true,
        playbackRequested = true,
        audioAudible = true,
        tuningStage = TuningStage.READY,
        playerPhase = ConnectionPhase.LIVE,
        recoveryActive = true,
        offline = true,
        permanentFailure = true,
        icyIntervalBytes = 480_000,
        icyBitrateBps = 128_000,
        tunedAtMs = 500L,
        readyAtMs = 1_000L,
        accumulatedAudibleMs = 2_000L,
        audibleSinceMs = 4_000L
    )

    @Test
    fun initialSnapshotIsIdleAndHasNoPendingArtworkOrNotice() {
        val state = store.session.value

        assertEquals(PlaybackSessionState(), state)
        assertEquals(ConnectionPhase.IDLE, state.effectivePhase)
        assertFalse(state.isTuning)
        assertFalse(state.isArtworkPending())
        assertEquals(0L, state.accumulatedAudibleMs)
        assertNull(state.audibleSinceMs)
        assertNull(state.missingTrackNotice(300_000L))
    }

    @Test
    fun connectionAndTuningEnumsExposeTheWaveSixStates() {
        assertEquals(
            listOf("IDLE", "CONNECTING", "LIVE", "RECOVERING", "ERROR"),
            ConnectionPhase.values().map { it.name }
        )
        assertEquals(
            listOf("IDLE", "TUNING", "READY"),
            TuningStage.values().map { it.name }
        )
    }

    @Test
    fun reduceUsesItsExplicitTimeWithoutReadingClockOrPublishing() {
        val pureStore = PlaybackSessionStore { error("Reducer must not read the clock") }
        val original = PlaybackSessionState(playbackRequested = true)
        val result = pureStore.reduce(
            original,
            PlaybackSignal.ChannelSelected("harbor"),
            4_321L
        )

        assertEquals(
            original.copy(
                activeChannelId = "harbor",
                tuningStage = TuningStage.TUNING,
                playerPhase = ConnectionPhase.CONNECTING,
                tunedAtMs = 4_321L
            ),
            result
        )
        assertEquals(PlaybackSessionState(playbackRequested = true), original)
        assertEquals(PlaybackSessionState(), pureStore.session.value)
    }

    @Test
    fun dispatchPublishesAndReturnsTheSameSnapshot() {
        val result = store.dispatch(PlaybackSignal.ChannelSelected("harbor"))

        assertSame(result, store.session.value)
        assertEquals("harbor", result.activeChannelId)
        assertEquals(nowMs, result.tunedAtMs)
    }

    @Test
    fun liveHubPublishesAllMetadataInOneSessionSnapshot() {
        val announcement = ProgramAnnouncement.parse("Northbound - Afterglow")
        val recording = TrackArtworkResolver.RecordingMeta(
            coverUrl = "https://images.example/cover.jpg",
            recordingTitle = "Afterglow",
            artistCredit = "Northbound"
        )
        val specs = DecodedAudioSpecs(2, 44_100, 128, "MP3")

        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("harbor"))
        LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(announcement))
        LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(recording.coverUrl))
        LivePlaybackHub.dispatch(PlaybackSignal.RecordingMetaUpdated(recording))
        LivePlaybackHub.dispatch(PlaybackSignal.AudioSpecsUpdated(specs))
        LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(true))
        LivePlaybackHub.dispatch(PlaybackSignal.IcyTimingUpdated(16_000, 128_000))
        val result = LivePlaybackHub.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )

        assertSame(result, LivePlaybackHub.session.value)
        assertSame(result, LivePlaybackHub.snapshot())
        assertEquals("harbor", result.activeChannelId)
        assertEquals(announcement, result.announcement)
        assertEquals(recording.coverUrl, result.artworkUri)
        assertEquals(recording, result.recordingMeta)
        assertEquals(specs, result.audioSpecs)
        assertEquals(16_000, result.icyIntervalBytes)
        assertEquals(128_000, result.icyBitrateBps)
        assertTrue(result.artworkBusy)
        assertTrue(result.playbackRequested)
        assertTrue(result.audioAudible)
        assertEquals(TuningStage.READY, result.tuningStage)
        assertEquals(ConnectionPhase.LIVE, result.effectivePhase)

        assertEquals(
            PlaybackSessionState(),
            LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        )
        assertEquals(PlaybackSessionState(), LivePlaybackHub.snapshot())
    }

    @Test
    fun nullableMetadataSignalsClearOnlyTheirOwnFields() {
        val original = populatedState()
        val cases = listOf(
            PlaybackSignal.AnnouncementReceived(null) to original.copy(announcement = null),
            PlaybackSignal.ArtworkUpdated(null) to original.copy(artworkUri = null),
            PlaybackSignal.RecordingMetaUpdated(null) to original.copy(recordingMeta = null),
            PlaybackSignal.AudioSpecsUpdated(null) to original.copy(audioSpecs = null),
            PlaybackSignal.ArtworkLoadingChanged(false) to original.copy(artworkBusy = false),
            PlaybackSignal.IcyTimingUpdated(null, null) to original.copy(
                icyIntervalBytes = null,
                icyBitrateBps = null
            )
        )

        cases.forEach { (signal, expected) ->
            assertEquals(expected, store.reduce(original, signal, 9_000L))
        }
    }

    @Test
    fun effectivePhasePrioritizesPlayIntentThenFailureThenRecovery() {
        ConnectionPhase.values().forEach { player ->
            val base = PlaybackSessionState(
                playbackRequested = true,
                playerPhase = player
            )
            assertEquals(player, base.effectivePhase)
            assertEquals(
                ConnectionPhase.RECOVERING,
                base.copy(recoveryActive = true).effectivePhase
            )
            assertEquals(
                ConnectionPhase.RECOVERING,
                base.copy(offline = true).effectivePhase
            )
            assertEquals(
                ConnectionPhase.ERROR,
                base.copy(
                    permanentFailure = true,
                    offline = true,
                    recoveryActive = true
                ).effectivePhase
            )
            assertEquals(
                ConnectionPhase.IDLE,
                base.copy(
                    playbackRequested = false,
                    permanentFailure = true,
                    offline = true,
                    recoveryActive = true
                ).effectivePhase
            )
        }
    }

    @Test
    fun transportUpdatesDoNotClearRecoveryUntilRecoverySignalArrives() {
        store.dispatch(PlaybackSignal.ChannelSelected("harbor"))
        store.dispatch(PlaybackSignal.RecoveryUpdated(true, true, false))

        ConnectionPhase.values().forEach { phase ->
            val state = store.dispatch(
                PlaybackSignal.TransportUpdated(true, false, phase)
            )
            assertEquals(phase, state.playerPhase)
            assertEquals(ConnectionPhase.RECOVERING, state.effectivePhase)
        }

        store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertTrue(store.session.value.recoveryActive)
        assertTrue(store.session.value.offline)

        val restored = store.dispatch(
            PlaybackSignal.RecoveryUpdated(false, false, false)
        )
        assertEquals(ConnectionPhase.LIVE, restored.effectivePhase)
    }

    @Test
    fun selectingAChannelOnlyTunesWhenPlaybackWasRequested() {
        val selected = store.dispatch(PlaybackSignal.ChannelSelected("harbor"))

        assertEquals(TuningStage.IDLE, selected.tuningStage)
        assertEquals(ConnectionPhase.IDLE, selected.effectivePhase)
        assertFalse(selected.isTuning)
        assertFalse(selected.isArtworkPending())

        val tuning = store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.CONNECTING)
        )
        assertEquals(TuningStage.TUNING, tuning.tuningStage)
        assertTrue(tuning.isTuning)
        assertTrue(tuning.isArtworkPending())
        assertEquals(0L, tuning.readyAtMs)
    }

    @Test
    fun changingChannelResetsChannelDataAndRecoveryButPreservesPlayIntent() {
        val original = populatedState()
        val result = store.reduce(
            original,
            PlaybackSignal.ChannelSelected("ridge"),
            9_000L
        )

        assertEquals(
            PlaybackSessionState(
                activeChannelId = "ridge",
                playbackRequested = true,
                tuningStage = TuningStage.TUNING,
                playerPhase = ConnectionPhase.CONNECTING,
                tunedAtMs = 9_000L
            ),
            result
        )
        assertNull(result.missingTrackNotice(300_000L))
    }

    @Test
    fun selectingSameChannelPreservesTheEntireSnapshot() {
        val original = populatedState()

        assertSame(
            original,
            store.reduce(original, PlaybackSignal.ChannelSelected("harbor"), 9_000L)
        )
    }

    @Test
    fun clearingSelectionResetsChannelDataWithoutClearingPlayIntent() {
        assertEquals(
            PlaybackSessionState(playbackRequested = true, tunedAtMs = 9_000L),
            store.reduce(populatedState(), PlaybackSignal.ChannelSelected(null), 9_000L)
        )
    }

    @Test
    fun announcementsDoNotCompleteTuningOrChangeReadyTime() {
        store.dispatch(PlaybackSignal.ChannelSelected("harbor"))
        store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.CONNECTING)
        )

        listOf(
            ProgramAnnouncement.parse("Northbound - Afterglow"),
            ProgramAnnouncement.parse("Advertisement"),
            ProgramAnnouncement.parse(""),
            null
        ).forEach { announcement ->
            val state = store.dispatch(
                PlaybackSignal.AnnouncementReceived(announcement)
            )
            assertEquals(announcement, state.announcement)
            assertEquals(TuningStage.TUNING, state.tuningStage)
            assertEquals(0L, state.readyAtMs)
        }

        nowMs = 5_000L
        val ready = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(TuningStage.READY, ready.tuningStage)
        assertEquals(5_000L, ready.readyAtMs)
        assertEquals(0L, ready.accumulatedAudibleMs)
        assertEquals(5_000L, ready.audibleSinceMs)
    }

    @Test
    fun explicitTuningStageAndArtworkLoadingRespectPlayIntent() {
        startPlayback()

        TuningStage.values().forEach { stage ->
            store.dispatch(PlaybackSignal.TuningStageUpdated(stage))
            listOf(false, true).forEach { busy ->
                val state = store.dispatch(PlaybackSignal.ArtworkLoadingChanged(busy))
                assertEquals(stage == TuningStage.TUNING, state.isTuning)
                assertEquals(stage == TuningStage.TUNING || busy, state.isArtworkPending())
                assertFalse(state.copy(playbackRequested = false).isTuning)
                assertFalse(state.copy(playbackRequested = false).isArtworkPending())
            }
        }
    }

    @Test
    fun stoppingResetsReadyTimeTuningAndArtworkLoading() {
        startPlayback()
        store.dispatch(PlaybackSignal.ArtworkLoadingChanged(true))
        store.dispatch(PlaybackSignal.RecoveryUpdated(true, true, true))
        nowMs += 10_000L
        val silent = store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.CONNECTING)
        )
        assertEquals(10_000L, silent.accumulatedAudibleMs)

        val stopped = store.dispatch(
            PlaybackSignal.TransportUpdated(false, false, ConnectionPhase.LIVE)
        )

        assertEquals(TuningStage.IDLE, stopped.tuningStage)
        assertEquals(0L, stopped.readyAtMs)
        assertEquals(0L, stopped.accumulatedAudibleMs)
        assertNull(stopped.audibleSinceMs)
        assertFalse(stopped.artworkBusy)
        assertEquals(ConnectionPhase.LIVE, stopped.playerPhase)
        assertEquals(ConnectionPhase.IDLE, stopped.effectivePhase)
        assertTrue(stopped.recoveryActive)
        assertTrue(stopped.offline)
        assertTrue(stopped.permanentFailure)
        assertNull(stopped.missingTrackNotice(300_000L))

        nowMs = 100_000L
        val resumed = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(nowMs, resumed.readyAtMs)
        assertEquals(0L, resumed.accumulatedAudibleMs)
        assertEquals(nowMs, resumed.audibleSinceMs)
        assertNull(resumed.missingTrackNotice(nowMs + 30_000L))
        assertEquals("No track info received", resumed.missingTrackNotice(nowMs + 30_001L))
    }

    @Test
    fun defaultMissingTrackGraceIsStrictlyGreaterThanThirtySeconds() {
        val state = startPlayback()

        assertNull(state.missingTrackNotice(nowMs - 1L))
        assertNull(state.missingTrackNotice(nowMs + 29_999L))
        assertNull(state.missingTrackNotice(nowMs + 30_000L))
        assertEquals("No track info received", state.missingTrackNotice(nowMs + 30_001L))
    }

    @Test
    fun missingTrackNoticeRequiresRequestedAudiblePlaybackAndPositiveReadyTime() {
        val ready = startPlayback()
        val later = nowMs + 300_000L

        listOf(
            ready.copy(playbackRequested = false),
            ready.copy(audioAudible = false),
            ready.copy(readyAtMs = 0L),
            ready.copy(readyAtMs = -1L),
            ready.copy(readyAtMs = later + 1L)
        ).forEach { state ->
            assertNull(state.toString(), state.missingTrackNotice(later))
        }
    }

    @Test
    fun temporaryInaudibilityFreezesGraceAndResumesAccumulatedAudibleTime() {
        // Buffering, recovery and suppression can report different phases.
        // Audibility alone determines whether the listening clock advances.
        listOf(
            ConnectionPhase.CONNECTING,
            ConnectionPhase.RECOVERING,
            ConnectionPhase.LIVE
        ).forEach { silentPhase ->
            store.dispatch(PlaybackSignal.ClearAll)
            val readyAt = startPlayback().readyAtMs
            nowMs += 10_000L

            val silent = store.dispatch(
                PlaybackSignal.TransportUpdated(true, false, silentPhase)
            )
            assertEquals(10_000L, silent.accumulatedAudibleMs)
            assertNull(silent.audibleSinceMs)
            assertEquals(readyAt, silent.readyAtMs)

            nowMs += 120_000L
            val stillSilent = store.dispatch(
                PlaybackSignal.TransportUpdated(true, false, silentPhase)
            )
            assertEquals(10_000L, stillSilent.accumulatedAudibleMs)
            assertNull(stillSilent.audibleSinceMs)
            assertNull(stillSilent.missingTrackNotice(nowMs))

            val resumed = store.dispatch(
                PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
            )
            assertEquals(readyAt, resumed.readyAtMs)
            assertEquals(10_000L, resumed.accumulatedAudibleMs)
            assertEquals(nowMs, resumed.audibleSinceMs)
            assertNull(resumed.missingTrackNotice(nowMs))
            assertNull(resumed.missingTrackNotice(nowMs + 19_999L))
            assertNull(resumed.missingTrackNotice(nowMs + 20_000L))
            assertEquals(
                "No track info received",
                resumed.missingTrackNotice(nowMs + 20_001L)
            )

            nowMs += 5_000L
            val silentAgain = store.dispatch(
                PlaybackSignal.TransportUpdated(true, false, silentPhase)
            )
            assertEquals(15_000L, silentAgain.accumulatedAudibleMs)
            assertNull(silentAgain.audibleSinceMs)

            nowMs += 900_000L
            val resumedAgain = store.dispatch(
                PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
            )
            assertEquals(readyAt, resumedAgain.readyAtMs)
            assertEquals(15_000L, resumedAgain.accumulatedAudibleMs)
            assertEquals(nowMs, resumedAgain.audibleSinceMs)
            assertNull(resumedAgain.missingTrackNotice(nowMs + 15_000L))
            assertEquals(
                "No track info received",
                resumedAgain.missingTrackNotice(nowMs + 15_001L)
            )
        }
    }

    @Test
    fun repeatedAudibleReportsDoNotRestartOrDoubleCountTheCurrentInterval() {
        val origin = startPlayback().readyAtMs

        nowMs += 10_000L
        val firstReport = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(0L, firstReport.accumulatedAudibleMs)
        assertEquals(origin, firstReport.audibleSinceMs)

        nowMs += 10_000L
        val secondReport = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(0L, secondReport.accumulatedAudibleMs)
        assertEquals(origin, secondReport.audibleSinceMs)
        assertNull(secondReport.missingTrackNotice(origin + 30_000L))
        assertEquals(
            "No track info received",
            secondReport.missingTrackNotice(origin + 30_001L)
        )

        nowMs += 5_000L
        val silent = store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.LIVE)
        )
        assertEquals(25_000L, silent.accumulatedAudibleMs)
        assertNull(silent.audibleSinceMs)

        nowMs += 100_000L
        val resumed = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(25_000L, resumed.accumulatedAudibleMs)
        assertNull(resumed.missingTrackNotice(nowMs + 5_000L))
        assertEquals("No track info received", resumed.missingTrackNotice(nowMs + 5_001L))
    }

    @Test
    fun icyTimingChangesDuringSilencePreserveAccumulatedAudibleTime() {
        val origin = startPlayback().readyAtMs
        nowMs += 20_000L
        store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.CONNECTING)
        )

        nowMs += 600_000L
        val updated = store.dispatch(
            PlaybackSignal.IcyTimingUpdated(480_000, 128_000)
        )
        assertEquals(origin, updated.readyAtMs)
        assertEquals(20_000L, updated.accumulatedAudibleMs)
        assertNull(updated.audibleSinceMs)
        assertNull(updated.missingTrackNotice(nowMs))

        val resumed = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(20_000L, resumed.accumulatedAudibleMs)
        assertNull(resumed.missingTrackNotice(nowMs + 40_000L))
        assertEquals("No track info received", resumed.missingTrackNotice(nowMs + 40_001L))

        val capped = store.dispatch(
            PlaybackSignal.IcyTimingUpdated(Int.MAX_VALUE, 1)
        )
        assertEquals(20_000L, capped.accumulatedAudibleMs)
        assertEquals(resumed.audibleSinceMs, capped.audibleSinceMs)
        assertNull(capped.missingTrackNotice(nowMs + 280_000L))
        assertEquals("No track info received", capped.missingTrackNotice(nowMs + 280_001L))
    }

    @Test
    fun everyNonNullAnnouncementSuppressesNoticeWithoutResettingReadyTime() {
        val readyAt = startPlayback().readyAtMs
        nowMs += 60_000L

        listOf(
            ProgramAnnouncement.parse("Northbound - Afterglow"),
            ProgramAnnouncement.parse("Advertisement"),
            ProgramAnnouncement.parse("Harbor Radio"),
            ProgramAnnouncement.parse("")
        ).forEach { announcement ->
            val present = store.dispatch(
                PlaybackSignal.AnnouncementReceived(announcement)
            )
            assertEquals(readyAt, present.readyAtMs)
            assertNull(present.missingTrackNotice(nowMs))

            val absent = store.dispatch(PlaybackSignal.AnnouncementReceived(null))
            assertEquals(readyAt, absent.readyAtMs)
            assertEquals("No track info received", absent.missingTrackNotice(nowMs))
        }
    }

    @Test
    fun catalogMetadataAloneDoesNotSuppressMissingAnnouncementNotice() {
        startPlayback()
        val state = store.dispatch(
            PlaybackSignal.RecordingMetaUpdated(
                TrackArtworkResolver.RecordingMeta(
                    coverUrl = null,
                    recordingTitle = "Afterglow",
                    artistCredit = "Northbound"
                )
            )
        )

        assertNull(state.announcement)
        assertEquals("No track info received", state.missingTrackNotice(nowMs + 30_001L))
    }

    @Test
    fun icyTimingUsesTwoMetadataIntervalsWithThirtySecondFloor() {
        startPlayback()
        val state = store.dispatch(PlaybackSignal.IcyTimingUpdated(480_000, 128_000))

        assertNull(state.missingTrackNotice(nowMs + 59_999L))
        assertNull(state.missingTrackNotice(nowMs + 60_000L))
        assertEquals("No track info received", state.missingTrackNotice(nowMs + 60_001L))
    }

    @Test
    fun icyTimingGraceIsClampedAndInvalidTimingUsesDefault() {
        val ready = startPlayback()
        val cases = listOf(
            Triple<Int?, Int?, Long>(null, 128_000, 30_000L),
            Triple<Int?, Int?, Long>(480_000, null, 30_000L),
            Triple<Int?, Int?, Long>(0, 128_000, 30_000L),
            Triple<Int?, Int?, Long>(480_000, -1, 30_000L),
            Triple<Int?, Int?, Long>(-1, 128_000, 30_000L),
            Triple<Int?, Int?, Long>(1, 128_000, 30_000L),
            Triple<Int?, Int?, Long>(Int.MAX_VALUE, 1, 300_000L)
        )

        cases.forEach { (interval, bitrate, grace) ->
            val state = ready.copy(icyIntervalBytes = interval, icyBitrateBps = bitrate)
            assertNull(state.missingTrackNotice(ready.readyAtMs + grace))
            assertEquals(
                "No track info received",
                state.missingTrackNotice(ready.readyAtMs + grace + 1L)
            )
        }
    }

    @Test
    fun icyGraceChecksAdjacentMillisecondsAtFloorIntervalAndCap() {
        val playbackOrigin = startPlayback().readyAtMs

        // Explicit expectations also distinguish truncation from rounding.
        val boundaries = listOf(
            Triple(239_999, 128_000, 30_000L),
            Triple(240_000, 128_000, 30_000L),
            Triple(240_007, 128_000, 30_000L),
            Triple(240_008, 128_000, 30_001L),
            Triple(480_007, 128_000, 60_000L),
            Triple(480_008, 128_000, 60_001L),
            Triple(2_399_992, 128_000, 299_999L),
            Triple(2_400_000, 128_000, 300_000L),
            Triple(2_400_008, 128_000, 300_000L),
            Triple(Int.MAX_VALUE, 128_000, 300_000L),
            Triple(Int.MAX_VALUE, Int.MAX_VALUE, 30_000L)
        )

        boundaries.forEach { (bytes, bitsPerSecond, graceMs) ->
            val label = "interval=$bytes bitrate=$bitsPerSecond grace=$graceMs"
            val snapshot = store.dispatch(
                PlaybackSignal.IcyTimingUpdated(bytes, bitsPerSecond)
            )
            val deadline = playbackOrigin + graceMs

            assertEquals(label, playbackOrigin, snapshot.readyAtMs)
            assertNull(label, snapshot.missingTrackNotice(deadline - 1L))
            assertNull(label, snapshot.missingTrackNotice(deadline))
            assertEquals(
                label,
                "No track info received",
                snapshot.missingTrackNotice(deadline + 1L)
            )
        }
    }

    @Test
    fun invalidIcyTimingReplacesAnEarlierCappedGraceWithTheFloor() {
        val playbackOrigin = startPlayback().readyAtMs
        val invalidPairs = listOf(
            null to null,
            null to 128_000,
            480_000 to null,
            0 to 128_000,
            480_000 to 0,
            Int.MIN_VALUE to 128_000,
            480_000 to Int.MIN_VALUE,
            -1 to -1
        )

        invalidPairs.forEach { (bytes, bitsPerSecond) ->
            store.dispatch(PlaybackSignal.IcyTimingUpdated(Int.MAX_VALUE, 1))
            val snapshot = store.dispatch(
                PlaybackSignal.IcyTimingUpdated(bytes, bitsPerSecond)
            )
            val label = "interval=$bytes bitrate=$bitsPerSecond"

            assertEquals(label, bytes, snapshot.icyIntervalBytes)
            assertEquals(label, bitsPerSecond, snapshot.icyBitrateBps)
            assertEquals(label, playbackOrigin, snapshot.readyAtMs)
            assertNull(label, snapshot.missingTrackNotice(playbackOrigin + 29_999L))
            assertNull(label, snapshot.missingTrackNotice(playbackOrigin + 30_000L))
            assertEquals(
                label,
                "No track info received",
                snapshot.missingTrackNotice(playbackOrigin + 30_001L)
            )
        }
    }

    @Test
    fun lateIcyTimingChangesTheDeadlineWithoutRestartingPlaybackAge() {
        val playbackOrigin = startPlayback().readyAtMs
        nowMs = playbackOrigin + 45_000L
        assertEquals(
            "No track info received",
            store.session.value.missingTrackNotice(nowMs)
        )

        val extended = store.dispatch(
            PlaybackSignal.IcyTimingUpdated(480_000, 128_000)
        )
        assertEquals(playbackOrigin, extended.readyAtMs)
        assertNull(extended.missingTrackNotice(nowMs))
        assertNull(extended.missingTrackNotice(playbackOrigin + 60_000L))
        assertEquals(
            "No track info received",
            extended.missingTrackNotice(playbackOrigin + 60_001L)
        )

        val capped = store.dispatch(
            PlaybackSignal.IcyTimingUpdated(Int.MAX_VALUE, 1)
        )
        assertEquals(playbackOrigin, capped.readyAtMs)
        assertNull(capped.missingTrackNotice(playbackOrigin + 300_000L))
        assertEquals(
            "No track info received",
            capped.missingTrackNotice(playbackOrigin + 300_001L)
        )

        val shortened = store.dispatch(PlaybackSignal.IcyTimingUpdated(1, 128_000))
        assertEquals(playbackOrigin, shortened.readyAtMs)
        assertEquals("No track info received", shortened.missingTrackNotice(nowMs))
        assertNull(capped.missingTrackNotice(nowMs))
    }

    @Test
    fun missingTrackDeadlineUsesLongElapsedTimeAtLargeClockValues() {
        nowMs = Long.MAX_VALUE - 400_000L
        val playbackOrigin = startPlayback().readyAtMs
        val snapshot = store.dispatch(
            PlaybackSignal.IcyTimingUpdated(Int.MAX_VALUE, 1)
        )

        assertNull(snapshot.missingTrackNotice(playbackOrigin - 1L))
        assertNull(snapshot.missingTrackNotice(playbackOrigin + 299_999L))
        assertNull(snapshot.missingTrackNotice(playbackOrigin + 300_000L))
        assertEquals(
            "No track info received",
            snapshot.missingTrackNotice(playbackOrigin + 300_001L)
        )
        assertEquals("No track info received", snapshot.missingTrackNotice(Long.MAX_VALUE))
    }

    @Test
    fun liveHubAppliesEveryRecoveryCombinationBeforeAndAfterTransportUpdates() {
        val recoveryCases = listOf(
            PlaybackSignal.RecoveryUpdated(false, false, false) to null,
            PlaybackSignal.RecoveryUpdated(true, false, false) to ConnectionPhase.RECOVERING,
            PlaybackSignal.RecoveryUpdated(false, true, false) to ConnectionPhase.RECOVERING,
            PlaybackSignal.RecoveryUpdated(true, true, false) to ConnectionPhase.RECOVERING,
            PlaybackSignal.RecoveryUpdated(false, false, true) to ConnectionPhase.ERROR,
            PlaybackSignal.RecoveryUpdated(true, false, true) to ConnectionPhase.ERROR,
            PlaybackSignal.RecoveryUpdated(false, true, true) to ConnectionPhase.ERROR,
            PlaybackSignal.RecoveryUpdated(true, true, true) to ConnectionPhase.ERROR
        )

        ConnectionPhase.values().forEach { transportPhase ->
            listOf(false, true).forEach { requested ->
                recoveryCases.forEach { (signal, overridePhase) ->
                    listOf(false, true).forEach { recoveryFirst ->
                        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
                        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("harbor"))
                        val transport = PlaybackSignal.TransportUpdated(
                            requested,
                            requested,
                            transportPhase
                        )
                        val signals = if (recoveryFirst) {
                            listOf(signal, transport)
                        } else {
                            listOf(transport, signal)
                        }
                        signals.forEach { LivePlaybackHub.dispatch(it) }
                        val snapshot = LivePlaybackHub.snapshot()
                        val expected = if (requested) {
                            overridePhase ?: transportPhase
                        } else {
                            ConnectionPhase.IDLE
                        }
                        val label = "$transport $signal recoveryFirst=$recoveryFirst"

                        assertEquals(label, expected, snapshot.effectivePhase)
                        assertEquals(label, transportPhase, snapshot.playerPhase)
                        assertEquals(label, signal.recovering, snapshot.recoveryActive)
                        assertEquals(label, signal.offline, snapshot.offline)
                        assertEquals(label, signal.permanentFailure, snapshot.permanentFailure)
                        assertSame(snapshot, LivePlaybackHub.session.value)

                        val cleared = LivePlaybackHub.dispatch(
                            PlaybackSignal.RecoveryUpdated(false, false, false)
                        )
                        assertEquals(
                            label,
                            if (requested) transportPhase else ConnectionPhase.IDLE,
                            cleared.effectivePhase
                        )
                    }
                }
            }
        }
    }

    @Test
    fun recoveryFlagsDoNotRestartGraceOrReplaceAudibilityAsTheNoticeGate() {
        val playbackOrigin = startPlayback().readyAtMs
        store.dispatch(PlaybackSignal.IcyTimingUpdated(480_000, 128_000))
        nowMs = playbackOrigin + 60_001L

        val stages = listOf(
            PlaybackSignal.RecoveryUpdated(true, false, false) to ConnectionPhase.RECOVERING,
            PlaybackSignal.RecoveryUpdated(false, true, false) to ConnectionPhase.RECOVERING,
            PlaybackSignal.RecoveryUpdated(true, true, true) to ConnectionPhase.ERROR,
            PlaybackSignal.RecoveryUpdated(false, false, true) to ConnectionPhase.ERROR,
            PlaybackSignal.RecoveryUpdated(false, false, false) to ConnectionPhase.LIVE
        )

        stages.forEach { (signal, expectedPhase) ->
            val snapshot = store.dispatch(signal)
            assertEquals(expectedPhase, snapshot.effectivePhase)
            assertEquals(playbackOrigin, snapshot.readyAtMs)
            assertNull(snapshot.missingTrackNotice(playbackOrigin + 60_000L))
            assertEquals("No track info received", snapshot.missingTrackNotice(nowMs))

            val silent = store.dispatch(
                PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.LIVE)
            )
            assertEquals(expectedPhase, silent.effectivePhase)
            assertEquals(playbackOrigin, silent.readyAtMs)
            assertEquals(60_001L, silent.accumulatedAudibleMs)
            assertNull(silent.audibleSinceMs)
            assertNull(silent.missingTrackNotice(nowMs))

            val audible = store.dispatch(
                PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
            )
            assertEquals(expectedPhase, audible.effectivePhase)
            assertEquals(playbackOrigin, audible.readyAtMs)
            assertEquals(60_001L, audible.accumulatedAudibleMs)
            assertEquals(nowMs, audible.audibleSinceMs)
            assertEquals("No track info received", audible.missingTrackNotice(nowMs))
        }
    }

    @Test
    fun channelChangeRequiresNewAudiblePlaybackAndRestoresDefaultGrace() {
        startPlayback()
        store.dispatch(PlaybackSignal.IcyTimingUpdated(480_000, 128_000))
        nowMs += 60_000L
        store.dispatch(
            PlaybackSignal.TransportUpdated(true, false, ConnectionPhase.CONNECTING)
        )
        assertEquals(60_000L, store.session.value.accumulatedAudibleMs)
        store.dispatch(PlaybackSignal.ChannelSelected("ridge"))
        nowMs += 300_000L

        assertEquals(0L, store.session.value.accumulatedAudibleMs)
        assertNull(store.session.value.audibleSinceMs)
        assertNull(store.session.value.missingTrackNotice(nowMs))

        val ready = store.dispatch(
            PlaybackSignal.TransportUpdated(true, true, ConnectionPhase.LIVE)
        )
        assertEquals(nowMs, ready.readyAtMs)
        assertEquals(0L, ready.accumulatedAudibleMs)
        assertEquals(nowMs, ready.audibleSinceMs)
        assertNull(ready.icyIntervalBytes)
        assertNull(ready.icyBitrateBps)
        assertNull(ready.missingTrackNotice(nowMs + 30_000L))
        assertEquals("No track info received", ready.missingTrackNotice(nowMs + 30_001L))
    }

    @Test
    fun clearAllDiscardsEveryField() {
        assertEquals(
            PlaybackSessionState(),
            store.reduce(populatedState(), PlaybackSignal.ClearAll, 99_000L)
        )
        startPlayback()
        assertEquals(PlaybackSessionState(), store.dispatch(PlaybackSignal.ClearAll))
        assertEquals(PlaybackSessionState(), store.session.value)
    }
}
