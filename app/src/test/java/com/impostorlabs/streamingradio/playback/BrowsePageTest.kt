package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.NoSampleRenderer
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.StationCatalog
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class BrowsePageTest {
    @Test fun pageOfOneConvertsExactlyOneRecord() {
        val converted = mutableListOf<Int>()
        val result = BrowsePage.map((0 until 2_000).toList(), 731, 1) { converted += it; "item:$it" }
        assertEquals(listOf(731), converted)
        assertEquals(listOf("item:731"), result)
    }

    @Test fun handlesLastPageAndOverflowWithoutConvertingUnrequestedRecords() {
        val items = (0..4).toList()
        assertEquals(listOf(4), BrowsePage.map(items, 2, 2) { it })
        assertEquals(items, BrowsePage.map(items, 0, Int.MAX_VALUE) { it })
        assertTrue(BrowsePage.map(items, Int.MAX_VALUE, Int.MAX_VALUE) { fail("No conversion"); it }.isEmpty())
        assertTrue(BrowsePage.map(emptyList<Int>(), 0, 1) { fail("No conversion"); it }.isEmpty())
    }

    @Test fun rejectsInvalidPageBeforeConversion() {
        listOf(-1 to 1, 0 to 0, 0 to -1).forEach { (page, size) ->
            try {
                BrowsePage.map(listOf(1), page, size) { fail("No conversion"); it }
                fail("Expected invalid page")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun catalogSearchRanksExactThenPrefixThenContainsTitleThenCategory() {
        withParityCatalog { _, catalog ->
            assertEquals(
                listOf("Nova", "Nova Soul", "Radio Nova Classic"),
                catalog.search("nova").map { it.title }
            )
            assertEquals(
                listOf("Nova", "Blue Note"),
                catalog.search("jazz").map { it.title }
            )
            assertTrue(catalog.search("   ").isEmpty())
        }
    }

    @Test fun browseTreeFallsBackOnMissingPlaylistAdvertisesSearchAndFormatsAaosPlaylists() {
        withParityCatalog { prefs, catalog ->
            val context = RuntimeEnvironment.getApplication()
            val composer = SessionMetadataComposer(context, prefs)
            prefs.activeBrowseParent = "/playlist/deleted-playlist"
            prefs.starredIds = emptySet()

            val phoneTree = BrowseTreeResolver(context, catalog, prefs, composer, isAutomotive = false)
            assertEquals(
                "Missing playlist must fall back to All stations",
                StreamingRadioService.ROUTE_CATALOG,
                phoneTree.activeParent()
            )
            assertTrue(phoneTree.rootExtras().getBoolean("android.media.browse.SEARCH_SUPPORTED"))
            assertEquals(
                listOf(
                    StreamingRadioService.ROUTE_STARRED,
                    StreamingRadioService.ROUTE_CATALOG,
                    StreamingRadioService.ROUTE_HISTORY,
                    StreamingRadioService.ROUTE_CATEGORIES
                ),
                phoneTree.children(StreamingRadioService.ROUTE_HOME, 0, 10)!!.map { it.mediaId }
            )
            assertNotNull(
                phoneTree.children(phoneTree.recentRoot().mediaId, 0, 5)?.firstOrNull()
            )

            val aaosTree = BrowseTreeResolver(context, catalog, prefs, composer, isAutomotive = true)
            val aaosLists = aaosTree.children(StreamingRadioService.ROUTE_LISTS, 0, 10)!!
            assertEquals(3, aaosLists.size)
            aaosLists.forEach { item ->
                assertEquals(false, item.mediaMetadata.isBrowsable)
                assertEquals(true, item.mediaMetadata.isPlayable)
                assertEquals(MediaMetadata.MEDIA_TYPE_PLAYLIST, item.mediaMetadata.mediaType)
            }
        }
    }

    @Test fun recoveryCoordinatorWatchdogEscalatesAfterFourFailures() {
        val context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork: Network = requireNotNull(cm.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, caps)

        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.playWhenReady).thenReturn(true)
        Mockito.`when`(player.playbackState).thenReturn(Player.STATE_BUFFERING)
        Mockito.`when`(player.currentMediaItem).thenReturn(
            androidx.media3.common.MediaItem.Builder().setMediaId("ch:1").build()
        )
        val phases = mutableListOf<StreamRecoveryCoordinator.RecoveryPhase>()
        val coordinator = StreamRecoveryCoordinator(
            context = context,
            player = player,
            onPhaseChanged = { phases += it }
        )
        try {
            coordinator.start()
            shadowOf(Looper.getMainLooper()).idle()

            // 12s buffering watchdog triggers a retry without an explicit onPlayerError.
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            shadowOf(Looper.getMainLooper()).idleFor(12_100, TimeUnit.MILLISECONDS)
            assertTrue(
                "12s buffering watchdog must enter BACKING_OFF, got=$phases",
                StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF in phases
            )

            // Three more transient errors (4 total) on healthy network escalate to FAILED_PERMANENT.
            repeat(3) {
                coordinator.onPlayerError(
                    PlaybackException(
                        "err",
                        null,
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                    )
                )
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                StreamRecoveryCoordinator.RecoveryPhase.FAILED_PERMANENT,
                coordinator.status
            )
        } finally {
            coordinator.stop()
        }
    }

    @Test fun recoveryCoordinatorWatchdogReArmsAcrossRealStalledExoPlayerRetries() {
        val context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork: Network = requireNotNull(cm.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, caps)

        val prepareCount = AtomicInteger(0)
        val stalledFactory = object : MediaSource.Factory by DefaultMediaSourceFactory(context) {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource =
                object : BaseMediaSource() {
                    override fun getMediaItem(): MediaItem = mediaItem
                    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
                        prepareCount.incrementAndGet()
                        // Never call refreshSourceInfo so ExoPlayer genuinely stays in STATE_BUFFERING.
                    }
                    override fun maybeThrowSourceInfoRefreshError() = Unit
                    override fun createPeriod(
                        id: MediaSource.MediaPeriodId,
                        allocator: Allocator,
                        startPositionUs: Long
                    ): MediaPeriod = throw UnsupportedOperationException("Never reaches period creation")
                    override fun releasePeriod(mediaPeriod: MediaPeriod) = Unit
                    override fun releaseSourceInternal() = Unit
                }
        }
        val player = ExoPlayer.Builder(context)
            .setRenderersFactory { _, _, _, _, _ ->
                arrayOf(object : NoSampleRenderer() {
                    override fun getName() = "StalledTestRenderer"
                    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
                })
            }
            .setMediaSourceFactory(stalledFactory)
            .build()
        val phases = mutableListOf<StreamRecoveryCoordinator.RecoveryPhase>()
        val coordinator = StreamRecoveryCoordinator(
            context = context,
            player = player,
            onPhaseChanged = { phases += it }
        )
        try {
            coordinator.start()
            shadowOf(Looper.getMainLooper()).idle()

            fun pumpUntil(condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!condition() && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
            }

            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId("ch:stalled")
                    .setUri("https://radio.example/stalled")
                    .build()
            )
            player.playWhenReady = true
            player.prepare()
            pumpUntil { player.playbackState == Player.STATE_BUFFERING && prepareCount.get() >= 1 }
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            assertEquals(1, prepareCount.get())

            // Drive 4 pure buffering stalls across real ExoPlayer recover() cycles (2s, 4s, 8s backoffs).
            // Stall 1 (12s) -> retry 1 (+2s) -> Stall 2 (12s) -> retry 2 (+4s) -> Stall 3 (12s) -> retry 3 (+8s) -> Stall 4 (12s) -> FAILED_PERMANENT.
            val backoffStepsMs = listOf(2_100L, 4_100L, 8_100L)
            backoffStepsMs.forEachIndexed { index, retryMs ->
                shadowOf(Looper.getMainLooper()).idleFor(12_100L, TimeUnit.MILLISECONDS)
                shadowOf(Looper.getMainLooper()).idleFor(retryMs, TimeUnit.MILLISECONDS)
                val expectedPrepares = index + 2
                pumpUntil { prepareCount.get() >= expectedPrepares }
                assertTrue(
                    "Retry #${index + 1} must re-prepare real ExoPlayer (prepareCount=${prepareCount.get()})",
                    prepareCount.get() >= expectedPrepares
                )
            }
            shadowOf(Looper.getMainLooper()).idleFor(12_100L, TimeUnit.MILLISECONDS)

            assertTrue(
                "Real ExoPlayer must have re-prepared across multiple watchdog retries, got prepareCount=${prepareCount.get()}",
                prepareCount.get() >= 4
            )
            assertEquals(
                "Four pure buffering stalls across re-armed watchdogs must escalate to FAILED_PERMANENT, phases=$phases",
                StreamRecoveryCoordinator.RecoveryPhase.FAILED_PERMANENT,
                coordinator.status
            )
        } finally {
            coordinator.stop()
            player.release()
        }
    }

    @Test fun bufferingWatchdogReArmsWhileProgressAdvancesAndOnBufferingStationTransition() {
        val context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork: Network = requireNotNull(cm.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, caps)

        var bufferedMs = 1_000L
        var activeItem = MediaItem.Builder().setMediaId("ch:station-a").build()
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.playWhenReady).thenReturn(true)
        Mockito.`when`(player.playbackState).thenReturn(Player.STATE_BUFFERING)
        Mockito.`when`(player.bufferedPosition).thenAnswer { bufferedMs }
        Mockito.`when`(player.currentMediaItem).thenAnswer { activeItem }

        val phases = mutableListOf<StreamRecoveryCoordinator.RecoveryPhase>()
        val coordinator = StreamRecoveryCoordinator(
            context = context,
            player = player,
            onPhaseChanged = { phases += it }
        )
        try {
            coordinator.start()
            shadowOf(Looper.getMainLooper()).idle()

            // Arm on Station A and advance bufferedPosition before the 12s deadline -> must stay HEALTHY.
            coordinator.onPlaybackStateChanged(Player.STATE_BUFFERING)
            bufferedMs = 4_000L
            shadowOf(Looper.getMainLooper()).idleFor(12_100L, TimeUnit.MILLISECONDS)
            assertEquals(
                "Advancing bufferedPosition must re-arm watchdog without escalating, phases=$phases",
                StreamRecoveryCoordinator.RecoveryPhase.HEALTHY,
                coordinator.status
            )

            // Transition to Station B while player stays continuously in STATE_BUFFERING (no new state callback).
            activeItem = MediaItem.Builder().setMediaId("ch:station-b").build()
            bufferedMs = 0L
            coordinator.onMediaItemTransition(activeItem, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)

            // Station B stalls with zero buffer progress -> fresh 12s watchdog must escalate to BACKING_OFF.
            shadowOf(Looper.getMainLooper()).idleFor(12_100L, TimeUnit.MILLISECONDS)
            assertEquals(
                "Transitioning to a new station while remaining in STATE_BUFFERING must arm a fresh watchdog, phases=$phases",
                StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF,
                coordinator.status
            )
        } finally {
            coordinator.stop()
        }
    }

    private fun withParityCatalog(block: (AppPreferences, StationCatalog) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        val prefs = AppPreferences(context)
        val catalog = StationCatalog.get(context)
        try {
            runBlocking {
                catalog.saveLocalPlaylist(
                    "Parity List",
                    """
                    #EXTM3U
                    #EXTINF:-1 group-title="Jazz",Nova
                    https://radio.example/nova
                    #EXTINF:-1 group-title="Soul",Nova Soul
                    https://radio.example/nova-soul
                    #EXTINF:-1 group-title="Hip-Hop",Radio Nova Classic
                    https://radio.example/nova-classic
                    #EXTINF:-1 group-title="Jazz",Blue Note
                    https://radio.example/blue-note
                    """.trimIndent()
                )
            }
            block(prefs, catalog)
        } finally {
            StationCatalog.resetForTest()
        }
    }
}
