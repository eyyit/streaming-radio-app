package com.impostorlabs.streamingradio.data

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.impostorlabs.streamingradio.playback.CollectionQueue
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PlayModeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val sp get() = context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)

    @Before fun clearPrefs() {
        sp.edit().clear().commit()
    }

    @Test fun freshInstallDefaultsToSavedOrderWithMostListenedDisabled() {
        val prefs = AppPreferences(context)
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
        assertFalse(prefs.mostListenedModeEnabled)
        assertEquals(listOf(QueuePlayMode.SAVED_ORDER, QueuePlayMode.SHUFFLE), QueuePlayMode.available(false))
        assertEquals(QueuePlayMode.SHUFFLE, prefs.cyclePlayMode())
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.cyclePlayMode())
    }

    @Test fun persistedModesRespectTheMostListenedGate() {
        for (enabled in listOf(false, true)) {
            for (mode in QueuePlayMode.values()) {
                for (stored in listOf(mode.storageKey, mode.name)) {
                    sp.edit().clear()
                        .putString(AppPreferences.KEY_PLAY_MODE, stored)
                        .putBoolean(AppPreferences.KEY_MOST_LISTENED_ENABLED, enabled)
                        .commit()
                    val prefs = AppPreferences(context)
                    assertEquals(mode.effective(enabled), prefs.playMode)
                    assertEquals(enabled, prefs.mostListenedModeEnabled)
                }
            }
        }
        sp.edit().putString(AppPreferences.KEY_PLAY_MODE, "unknown").commit()
        assertEquals(QueuePlayMode.SAVED_ORDER, AppPreferences(context).playMode)
    }

    @Test fun enablingGateStaysInCurrentModeAndDisablingFallsBackToSavedOrder() {
        val prefs = AppPreferences(context)
        prefs.mostListenedModeEnabled = true
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
        assertEquals(QueuePlayMode.MOST_LISTENED, prefs.cyclePlayMode())
        assertEquals(QueuePlayMode.SHUFFLE, prefs.cyclePlayMode())
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.cyclePlayMode())

        prefs.playMode = QueuePlayMode.MOST_LISTENED
        prefs.mostListenedModeEnabled = false
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
        assertFalse(prefs.mostListenedModeEnabled)
        prefs.mostListenedModeEnabled = true
        assertEquals(QueuePlayMode.SAVED_ORDER, AppPreferences(context).playMode)
    }

    @Test fun gatedAssignmentsAndShuffleAliasPersistEffectiveModes() {
        val prefs = AppPreferences(context)
        prefs.playMode = QueuePlayMode.MOST_LISTENED
        assertEquals(
            QueuePlayMode.SAVED_ORDER.storageKey,
            sp.getString(AppPreferences.KEY_PLAY_MODE, null)
        )
        prefs.randomStationOrder = true
        assertEquals(QueuePlayMode.SHUFFLE, AppPreferences(context).playMode)
        assertTrue(prefs.randomStationOrder)
        prefs.randomStationOrder = false
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
    }

    @Test fun bufferTierDefaultsAndBoundsUseThePublishedTiers() {
        val prefs = AppPreferences(context)
        assertEquals(StreamBufferTier.DEFAULT_TIER, prefs.bufferTierIndex)
        assertEquals(4, StreamBufferTier.TIERS.size)
        assertEquals(listOf(12_000, 32_000, 75_000, 150_000), StreamBufferTier.TIERS.map { it.floorMs })
        assertEquals(listOf(24_000, 64_000, 130_000, 240_000), StreamBufferTier.TIERS.map { it.ceilingMs })
        assertEquals(listOf(1_200, 2_200, 3_500, 5_000), StreamBufferTier.TIERS.map { it.initialPlayMs })
        assertEquals(listOf(3_000, 4_500, 7_500, 10_000), StreamBufferTier.TIERS.map { it.rebufferPlayMs })
        prefs.bufferTierIndex = -1
        assertEquals(0, prefs.bufferTierIndex)
        prefs.bufferTierIndex = Int.MAX_VALUE
        assertEquals(StreamBufferTier.TIERS.lastIndex, AppPreferences(context).bufferTierIndex)
        sp.edit().putInt(AppPreferences.KEY_BUFFER_TIER, -10).commit()
        assertEquals(0, prefs.bufferTierIndex)
    }

    @Test fun starsAndHistoryPersistWithoutSharingMutableCollections() {
        val prefs = AppPreferences(context)
        val ids = mutableSetOf("a")
        prefs.starredIds = ids
        ids += "b"
        assertEquals(setOf("a"), prefs.starredIds)
        assertTrue(prefs.toggleStar("b"))
        assertFalse(prefs.toggleStar("a"))
        assertEquals(setOf("b"), AppPreferences(context).starredIds)
        assertEquals(setOf("b"), AppPreferences.starredFlow.value)

        prefs.recordVisit("a")
        prefs.recordVisit("b")
        prefs.recordVisit("a")
        prefs.recordVisit(" ")
        assertEquals(listOf("a", "b"), AppPreferences(context).historyIds)
        repeat(AppPreferences.MAX_HISTORY + 2) { prefs.recordVisit("channel-$it") }
        assertEquals(AppPreferences.MAX_HISTORY, prefs.historyIds.size)
        assertEquals("channel-26", prefs.historyIds.first())
        assertEquals("channel-2", prefs.historyIds.last())
    }

    @Test fun queueSnapshotReconcilesMembershipWithoutRerankingSurvivors() {
        val snapshot = listOf("b", "a", "c")
        val updated = listOf("a", "c", "d")
        assertEquals(listOf("a", "c", "d"), CollectionQueue.reconcileSnapshot(snapshot, updated))
        val reranked = listOf("c", "a", "b", "d")
        assertEquals(listOf("b", "a", "c", "d"), CollectionQueue.reconcileSnapshot(snapshot, reranked))
    }

    @Test fun starredPublicationFollowsStorageAcrossInstances() {
        val first = AppPreferences(context)
        val second = AppPreferences(context)
        val supplied = mutableSetOf("one", "two")
        first.starredIds = supplied
        val published = AppPreferences.starredFlow.value
        supplied.clear()

        assertEquals(setOf("one", "two"), published)
        assertEquals(published, second.starredIds)
        assertFalse(second.toggleStar("one"))
        assertEquals(setOf("two"), first.starredIds)
        assertEquals(first.starredIds, AppPreferences.starredFlow.value)
        assertEquals(setOf("one", "two"), published)

        sp.edit().putStringSet(AppPreferences.KEY_STARRED, setOf("restored")).commit()
        val restored = AppPreferences(context)
        assertEquals(setOf("restored"), restored.starredIds)
        assertEquals(restored.starredIds, AppPreferences.starredFlow.value)
    }

    @Test fun parallelInstancesKeepEveryStarredAndListeningIncrement() {
        val instances = List(4) { AppPreferences(context) }
        val workers = Executors.newFixedThreadPool(instances.size)
        val start = CountDownLatch(1)
        try {
            val results = instances.mapIndexed { worker, prefs ->
                workers.submit {
                    check(start.await(10, TimeUnit.SECONDS))
                    repeat(20) { visit ->
                        check(prefs.toggleStar("station-$worker-$visit"))
                        prefs.addListeningTimeMs("shared", 1L)
                    }
                }
            }
            start.countDown()
            results.forEach { it.get(10, TimeUnit.SECONDS) }

            val expected = (0 until 4).flatMap { worker ->
                (0 until 20).map { visit -> "station-$worker-$visit" }
            }.toSet()
            assertEquals(expected, instances.first().starredIds)
            assertEquals(expected, AppPreferences.starredFlow.value)
            assertEquals(80L, instances.last().listeningTimeMs("shared"))
        } finally {
            start.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun wrongStoredTypesFallBackWithoutOverwritingSavedValues() {
        sp.edit()
            .putString(AppPreferences.KEY_ONLINE_ARTWORK, "invalid")
            .putInt(AppPreferences.KEY_ARTWORK_TRANSITIONS, 1)
            .putString(AppPreferences.KEY_SHOW_RELEASE_YEAR, "invalid")
            .putString(AppPreferences.KEY_BUFFER_TIER, "invalid")
            .putString(AppPreferences.KEY_STARRED, "invalid")
            .putBoolean(AppPreferences.KEY_HISTORY, true)
            .putBoolean(AppPreferences.KEY_REMOTE_PLAYLISTS, true)
            .putInt(AppPreferences.KEY_PRESET_ORDER, 1)
            .putInt(AppPreferences.KEY_ACTIVE_BROWSE, 1)
            .putInt(AppPreferences.KEY_CATALOG_SORT, 1)
            .putInt(AppPreferences.KEY_PLAY_MODE, 1)
            .putString(AppPreferences.KEY_MOST_LISTENED_ENABLED, "invalid")
            .putString("listen_ms_station", "invalid")
            .commit()

        val prefs = AppPreferences(context)
        assertTrue(prefs.onlineArtworkEnabled)
        assertTrue(prefs.artworkTransitionsEnabled)
        assertTrue(prefs.showReleaseYear)
        assertEquals(StreamBufferTier.DEFAULT_TIER, prefs.bufferTierIndex)
        assertEquals(emptySet<String>(), prefs.starredIds)
        assertEquals(emptySet<String>(), AppPreferences.starredFlow.value)
        assertEquals(emptyList<String>(), prefs.historyIds)
        assertEquals(emptyList<String>(), prefs.remotePlaylistLinks)
        assertEquals(emptyList<String>(), prefs.presetOrder)
        assertEquals("", prefs.activeBrowseParent)
        assertEquals(LibrarySortOrder.DEFAULT, prefs.catalogSortMode)
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
        assertFalse(prefs.mostListenedModeEnabled)
        assertEquals(0L, prefs.listeningTimeMs("station"))
        assertEquals("invalid", sp.getString(AppPreferences.KEY_BUFFER_TIER, null))
    }

    @Test fun playlistDecodingPreservesLegacyLinesAndJsonStringEntries() {
        val prefs = AppPreferences(context)
        sp.edit().putString(
            AppPreferences.KEY_REMOTE_PLAYLISTS,
            " https://example.test/one.m3u \n\nhttps://example.test/one.m3u\r\nhttps://example.test/two.m3u"
        ).commit()
        val links = listOf(
            "https://example.test/one.m3u",
            "https://example.test/one.m3u",
            "https://example.test/two.m3u"
        )
        assertEquals(links, prefs.remotePlaylistLinks)

        sp.edit().putString(
            AppPreferences.KEY_REMOTE_PLAYLISTS,
            """[" one ", null, 42, true, "", "one", " two "]"""
        ).commit()
        assertEquals(listOf("one", "one", "two"), prefs.remotePlaylistLinks)

        sp.edit().putString(AppPreferences.KEY_REMOTE_PLAYLISTS, "  [unfinished").commit()
        assertEquals(emptyList<String>(), prefs.remotePlaylistLinks)

        prefs.remotePlaylistLinks = listOf(" one ", "", " ", "one", " two ")
        assertEquals(listOf("one", "one", "two"), AppPreferences(context).remotePlaylistLinks)
        prefs.presetOrder = listOf("b", "b", "", "a")
        assertEquals(listOf("b", "b", "", "a"), AppPreferences(context).presetOrder)
    }

    @Test fun artworkSavesKeepNonblankPathsAndRemoveEmptySelections() {
        val prefs = AppPreferences(context)
        assertNull(prefs.customArtworkPath("station"))
        prefs.saveCustomArtworkPath("station", " artwork/station.png ")
        assertEquals(" artwork/station.png ", AppPreferences(context).customArtworkPath("station"))
        assertTrue(prefs.saveCustomArtworkPathSync("station", "artwork/replacement.png"))
        assertEquals("artwork/replacement.png", AppPreferences(context).customArtworkPath("station"))
        assertTrue(prefs.saveCustomArtworkPathSync("station", " \t"))
        assertFalse(sp.contains("custom_art_station"))
        prefs.saveCustomArtworkPath("station", "artwork/station.png")
        prefs.saveCustomArtworkPath("station", null)
        assertNull(AppPreferences(context).customArtworkPath("station"))
        assertFalse(sp.contains("custom_art_station"))
    }

    @Test fun listeningTotalsIgnoreNonpositiveDeltasAndSaturate() {
        val prefs = AppPreferences(context)
        prefs.addListeningTimeMs("station", 0L)
        prefs.addListeningTimeMs("station", -1L)
        assertFalse(sp.contains("listen_ms_station"))

        sp.edit().putLong("listen_ms_station", -20L).commit()
        assertEquals(0L, prefs.listeningTimeMs("station"))
        prefs.addListeningTimeMs("station", 5L)
        assertEquals(5L, prefs.listeningTimeMs("station"))

        prefs.addListeningTimeMs("station", Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, AppPreferences(context).listeningTimeMs("station"))
        prefs.addListeningTimeMs("station", 1L)
        assertEquals(Long.MAX_VALUE, prefs.listeningTimeMs("station"))
    }
}
