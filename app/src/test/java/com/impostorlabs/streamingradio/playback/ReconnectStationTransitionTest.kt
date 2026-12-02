package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.playback.StreamRecoveryCoordinator.RecoveryPhase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class ReconnectStationTransitionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun selectionItem(id: String, uri: String): MediaItem =
        MediaItem.Builder().setMediaId(id).setUri(uri).build()

    @Test
    fun stationTransitionCancelsPendingRetryAndResetsStatus() {
        withSelectionEpochs { probe ->
            probe.reportFailure()
            assertEquals(RecoveryPhase.BACKING_OFF, probe.coordinator.status)
            advancePendingWorkBy(1_499L)
            probe.assertRestarts(0)

            probe.transitionTo("ch:b", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            probe.transitionTo("ch:a", Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)

            advancePendingWorkBy(30_000L)
            probe.assertRestarts(0)
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            assertEquals(
                listOf(RecoveryPhase.BACKING_OFF, RecoveryPhase.HEALTHY),
                probe.phases
            )

            probe.reportFailure()
            advancePendingWorkBy(1_499L)
            probe.assertRestarts(0)
            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
        }
    }

    @Test
    fun artworkOnlyMediaIdChangeDoesNotResetRecoveryPhase() {
        withSelectionEpochs { probe ->
            probe.reportFailure()
            advancePendingWorkBy(1_000L)
            probe.transitionTo(artworkId("ch:a", 'a'))

            assertEquals(RecoveryPhase.BACKING_OFF, probe.coordinator.status)
            probe.assertRestarts(0)

            advancePendingWorkBy(499L)
            probe.transitionTo(artworkId("ch:a", 'b'))
            probe.assertRestarts(0)
            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
            assertEquals(listOf(RecoveryPhase.BACKING_OFF), probe.phases)
        }
    }

    @Test
    fun artworkUpdatesPreserveTheSecondAndThirdBackoffDelays() {
        withSelectionEpochs { probe ->
            probe.reportFailure()
            advancePendingWorkBy(1_500L)
            probe.assertRestarts(1)

            probe.reportFailure()
            advancePendingWorkBy(2_000L)
            probe.transitionTo(artworkId("ch:a", 'a'))
            advancePendingWorkBy(999L)
            probe.assertRestarts(1)
            advancePendingWorkBy(1L)
            probe.assertRestarts(2)

            probe.reportFailure()
            advancePendingWorkBy(5_999L)
            probe.transitionTo(artworkId("ch:a", 'b'))
            probe.assertRestarts(2)
            advancePendingWorkBy(1L)
            probe.assertRestarts(3)

            assertEquals(RecoveryPhase.BACKING_OFF, probe.coordinator.status)
            assertEquals(listOf(RecoveryPhase.BACKING_OFF), probe.phases)
        }
    }

    @Test
    fun removingArtworkFromAnInitiallyTaggedChannelKeepsItsPendingRetry() {
        val scoped = RadioStation.scopedMediaId("ch:a", "collection:night")
        withSelectionEpochs(initialMediaId = artworkId(scoped, 'a')) { probe ->
            probe.reportFailure()
            advancePendingWorkBy(750L)
            probe.transitionTo(artworkId(scoped, 'b'))
            probe.transitionTo(scoped)
            probe.transitionTo(scoped)

            assertEquals(RecoveryPhase.BACKING_OFF, probe.coordinator.status)
            advancePendingWorkBy(749L)
            probe.assertRestarts(0)
            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
            assertEquals(listOf(RecoveryPhase.BACKING_OFF), probe.phases)
        }
    }

    @Test
    fun distinctChannelWithTheSameArtworkAndEndpointResetsBackoff() {
        withSelectionEpochs(initialMediaId = artworkId("ch:a", 'a')) { probe ->
            probe.reportFailure()
            advancePendingWorkBy(1_500L)
            probe.assertRestarts(1)

            probe.reportFailure()
            advancePendingWorkBy(1_000L)
            probe.transitionTo(artworkId("ch:b", 'a'))
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)

            probe.reportFailure()
            advancePendingWorkBy(1_499L)
            probe.assertRestarts(1)
            advancePendingWorkBy(1L)
            probe.assertRestarts(2)

            // The old channel's second retry would have fired 500 ms later.
            advancePendingWorkBy(500L)
            probe.assertRestarts(2)
            assertEquals(
                listOf(
                    RecoveryPhase.BACKING_OFF,
                    RecoveryPhase.HEALTHY,
                    RecoveryPhase.BACKING_OFF
                ),
                probe.phases
            )
        }
    }

    @Test
    fun artworkUpdatePreservesPermanentFailureAndItsRecheckDeadline() {
        withSelectionEpochs { probe ->
            probe.reportFailure(permanent = true)
            assertEquals(RecoveryPhase.FAILED_PERMANENT, probe.coordinator.status)

            advancePendingWorkBy(24_999L)
            probe.transitionTo(artworkId("ch:a", 'c'))
            assertEquals(RecoveryPhase.FAILED_PERMANENT, probe.coordinator.status)
            assertEquals(listOf(RecoveryPhase.FAILED_PERMANENT), probe.phases)
            probe.assertRestarts(0)

            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
            assertEquals(
                listOf(RecoveryPhase.FAILED_PERMANENT, RecoveryPhase.BACKING_OFF),
                probe.phases
            )
        }
    }

    @Test
    fun trueChannelSwitchCancelsPermanentRecheckAndAcceptsFreshRecovery() {
        withSelectionEpochs { probe ->
            probe.reportFailure(permanent = true)
            advancePendingWorkBy(10_000L)
            probe.transitionTo(artworkId("ch:b", 'd'))

            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            advancePendingWorkBy(15_000L)
            probe.assertRestarts(0)
            assertEquals(
                listOf(RecoveryPhase.FAILED_PERMANENT, RecoveryPhase.HEALTHY),
                probe.phases
            )

            probe.reportFailure()
            advancePendingWorkBy(1_499L)
            probe.assertRestarts(0)
            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
            assertEquals(RecoveryPhase.BACKING_OFF, probe.coordinator.status)
        }
    }

    @Test
    fun artworkPreservesOfflineRecoveryWhileChannelSwitchCancelsIt() {
        withSelectionEpochs(online = false) { probe ->
            probe.reportFailure()
            assertEquals(RecoveryPhase.NO_INTERNET, probe.coordinator.status)

            advancePendingWorkBy(1_499L)
            probe.transitionTo(artworkId("ch:a", 'e'))
            assertEquals(RecoveryPhase.NO_INTERNET, probe.coordinator.status)
            advancePendingWorkBy(1L)
            probe.assertRestarts(0)
            assertEquals(listOf(RecoveryPhase.NO_INTERNET), probe.phases)

            probe.transitionTo(artworkId("ch:b", 'e'))
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            advancePendingWorkBy(30_000L)
            probe.assertRestarts(0)
            assertEquals(
                listOf(RecoveryPhase.NO_INTERNET, RecoveryPhase.HEALTHY),
                probe.phases
            )
        }
    }

    @Test
    fun artworkTransitionDoesNotUndoAUserPause() {
        withSelectionEpochs { probe ->
            probe.reportFailure()
            advancePendingWorkBy(1_000L)
            probe.playRequested = false
            probe.coordinator.onPlayWhenReadyChanged(
                false,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            )
            probe.transitionTo(artworkId("ch:a", 'f'))
            probe.reportFailure()

            advancePendingWorkBy(30_000L)
            probe.assertRestarts(0)
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            assertEquals(
                listOf(RecoveryPhase.BACKING_OFF, RecoveryPhase.HEALTHY),
                probe.phases
            )

            probe.playRequested = true
            probe.coordinator.onPlayWhenReadyChanged(
                true,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            )
            probe.reportFailure()
            advancePendingWorkBy(1_499L)
            probe.assertRestarts(0)
            advancePendingWorkBy(1L)
            probe.assertRestarts(1)
        }
    }

    private fun artworkId(channel: String, marker: Char): String =
        RadioStation.artworkTaggedMediaId(channel, marker.toString().repeat(64))

    private fun advancePendingWorkBy(milliseconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(milliseconds, TimeUnit.MILLISECONDS)
    }

    private fun withSelectionEpochs(
        online: Boolean = true,
        initialMediaId: String = "ch:a",
        assertions: (SelectionEpochFixture) -> Unit
    ) {
        val probe = SelectionEpochFixture(online, initialMediaId)
        try {
            probe.coordinator.start()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(RecoveryPhase.HEALTHY, probe.coordinator.status)
            assertions(probe)
        } finally {
            probe.coordinator.stop()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private inner class SelectionEpochFixture(
        online: Boolean,
        initialMediaId: String
    ) {
        var playRequested = true
        private var selectedItem = selectionItem(initialMediaId, "https://radio.example/shared")
        private val transportCalls = mutableListOf<String>()
        private val player = mock(Player::class.java)
        val phases = mutableListOf<RecoveryPhase>()
        val coordinator: StreamRecoveryCoordinator

        init {
            `when`(player.playWhenReady).thenAnswer { playRequested }
            `when`(player.currentMediaItem).thenAnswer { selectedItem }
            `when`(player.playbackState).thenReturn(Player.STATE_IDLE)

            doAnswer {
                transportCalls += "stop"
                null
            }.`when`(player).stop()
            doAnswer {
                transportCalls += "seekToDefaultPosition"
                null
            }.`when`(player).seekToDefaultPosition()
            doAnswer {
                transportCalls += "prepare"
                null
            }.`when`(player).prepare()
            doAnswer {
                transportCalls += "play"
                null
            }.`when`(player).play()

            val connectivity = mock(ConnectivityManager::class.java)
            val network = mock(Network::class.java)
            val capabilities = mock(NetworkCapabilities::class.java)
            `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true)
            `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(true)
            `when`(connectivity.allNetworks).thenReturn(
                if (online) arrayOf(network) else emptyArray<Network>()
            )
            `when`(connectivity.getNetworkCapabilities(network)).thenReturn(capabilities)

            val isolatedContext = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? =
                    if (name == Context.CONNECTIVITY_SERVICE) connectivity
                    else super.getSystemService(name)
            }
            coordinator = StreamRecoveryCoordinator(isolatedContext, player) {
                phases += it
            }
        }

        fun transitionTo(
            mediaId: String,
            reason: Int = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        ) {
            selectedItem = selectionItem(mediaId, "https://radio.example/shared")
            coordinator.onMediaItemTransition(selectedItem, reason)
        }

        fun reportFailure(permanent: Boolean = false) {
            coordinator.onPlayerError(
                PlaybackException(
                    "Synthetic stream failure",
                    if (permanent) FileNotFoundException("Synthetic missing stream") else null,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                )
            )
        }

        fun assertRestarts(count: Int) {
            val expectedCalls = List(count) {
                listOf("stop", "seekToDefaultPosition", "prepare", "play")
            }.flatten()
            assertEquals("Restart calls must retain their order and count", expectedCalls, transportCalls)
        }
    }
}
