/*
 * Copyright 2026 Impostor Labs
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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class AndroidAutoModeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private val localAppController
        get() = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            context.packageName,
            android.os.Process.myPid(),
            android.os.Process.myUid(),
            0,
            0,
            false,
            Bundle.EMPTY,
            true
        )

    private val androidAutoController
        get() = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            AndroidAutoHost.GEARHEAD_PACKAGE,
            4321,
            10123,
            0,
            0,
            true,
            Bundle.EMPTY,
            true
        )

    @Before
    fun setUp() {
        shadowOf(context as android.app.Application).declareComponentUnbindable(
            ComponentName(context, StreamingRadioService::class.java)
        )
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val sourceUrl = PlaylistLibrary.LOCAL_SNAPSHOT_URL
        val sources = JSONArray().put(
            JSONObject()
                .put("id", "morning")
                .put("url", sourceUrl)
                .put("name", "Morning Mix")
        )
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", sources.toString()).commit()

        val file = File(
            context.filesDir,
            "playlists/${PlaylistM3uCodec.stableKey(sourceUrl)}.m3u"
        )
        file.parentFile!!.mkdirs()
        file.writeText(
            "#EXTM3U\n" +
                "#EXTINF:-1 group-title=\"Hip Hop\",Classic FM\nhttps://radio.example/1\n" +
                "#EXTINF:-1 group-title=\"Jazz\",Blue Note\nhttps://radio.example/2\n" +
                "#EXTINF:-1 group-title=\"Rock\",Harbor Rock\nhttps://radio.example/3\n" +
                "#EXTINF:-1 group-title=\"Electronic\",Pulse FM\nhttps://radio.example/4\n" +
                "#EXTINF:-1 group-title=\"Ambient\",Drift Radio\nhttps://radio.example/5\n"
        )

        AppPreferences(context).apply {
            onlineArtworkEnabled = true
            starredIds = emptySet()
            historyIds = emptyList()
            presetOrder = emptyList()
            playMode = QueuePlayMode.SAVED_ORDER
            activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        }
    }

    @After
    fun tearDown() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @Test
    fun nativeSessionControlsExposeAndroidAutoProfile() {
        assertEquals(
            listOf(
                StreamingRadioService.ROUTE_STARRED,
                StreamingRadioService.ROUTE_CATALOG,
                StreamingRadioService.ROUTE_LISTS,
                StreamingRadioService.ROUTE_HISTORY
            ),
            NativeSessionControls.rootIds(automotive = false, hasFavorites = true, androidAuto = true)
        )
        assertEquals(
            listOf(
                NativeSessionControls.PlayerAction.FAVORITE,
                NativeSessionControls.PlayerAction.SHUFFLE,
                NativeSessionControls.PlayerAction.TRACK_ART
            ),
            NativeSessionControls.playerActions(automotive = false, artworkEnabled = true, androidAuto = true)
        )
        assertEquals(
            listOf(
                NativeSessionControls.PlayerAction.FAVORITE,
                NativeSessionControls.PlayerAction.SHUFFLE
            ),
            NativeSessionControls.playerActions(automotive = false, artworkEnabled = false, androidAuto = true)
        )
    }

    @Test
    fun composerSurfacesStationNameInSubtitleAndRemovesDuplicateBrowseSubtitlesForAndroidAuto() {
        if (BuildConfig.IS_AUTOMOTIVE) return
        val prefs = AppPreferences(context)
        val composer = SessionMetadataComposer(context, prefs)
        val station = RadioStation(
            channelId = "aa-1",
            title = "Classic FM",
            streamUri = "https://radio.example/1",
            category = "Hip Hop"
        )

        val browseMeta = composer.composeStationItemMetadata(
            station = station,
            collectionName = "Morning Mix",
            androidAuto = true
        )
        assertEquals("Classic FM", browseMeta.title)
        assertEquals("Hip Hop", browseMeta.subtitle)

        val music = ProgramAnnouncement.parse("Bone Thugs-N-Harmony - East 1999", station.title)
        val specs = DecodedAudioSpecs(2, 48_000, 128, "AAC", "AAC-LC")
        prefs.playMode = QueuePlayMode.SHUFFLE
        prefs.showAudioQuality = true
        val nowPlaying = composer.composeNowPlayingMetadata(
            station = station,
            announcement = music,
            recordingMeta = null,
            audioSpecs = specs,
            trackArtworkUri = Uri.parse("content://test.artwork/track/cover.jpg"),
            collectionName = "Favorites",
            diagnosticMode = false,
            androidAuto = true
        )
        assertEquals("East 1999", nowPlaying.title)
        assertEquals("Bone Thugs-N-Harmony · Classic FM", nowPlaying.subtitle)
        assertEquals("Favorites · ${specs.summaryLine()} · Shuffle", nowPlaying.description)

        val noTrack = composer.composeNowPlayingMetadata(
            station = station,
            announcement = null,
            recordingMeta = null,
            audioSpecs = specs,
            trackArtworkUri = null,
            collectionName = "Favorites",
            diagnosticMode = false,
            androidAuto = true
        )
        assertEquals("Classic FM", noTrack.title)
        assertEquals("Favorites · ${specs.summaryLine()} · Shuffle", noTrack.subtitle)
    }

    @Test
    fun browseTreeForAndroidAutoIncludesPlaylistsAndTabIcons() {
        if (BuildConfig.IS_AUTOMOTIVE) return
        val prefs = AppPreferences(context)
        val catalog = StationCatalog.get(context)
        val composer = SessionMetadataComposer(context, prefs)
        val tree = BrowseTreeResolver(
            context = context,
            catalog = catalog,
            settings = prefs,
            composer = composer,
            isAutomotive = false,
            isAndroidAuto = true
        )

        val rootChildren = tree.children(StreamingRadioService.ROUTE_HOME, 0, 20)!!
        assertEquals(
            listOf(
                StreamingRadioService.ROUTE_STARRED,
                StreamingRadioService.ROUTE_CATALOG,
                StreamingRadioService.ROUTE_LISTS,
                StreamingRadioService.ROUTE_HISTORY
            ),
            rootChildren.map { it.mediaId }
        )
        rootChildren.forEach { tab ->
            assertNotNull("Tab ${tab.mediaId} should have artwork icon", tab.mediaMetadata.artworkUri)
        }

        val playlists = tree.children(StreamingRadioService.ROUTE_LISTS, 0, 20)!!
        assertTrue(playlists.any { it.mediaId == "/playlist/morning" })

        val stations = tree.children(StreamingRadioService.ROUTE_CATALOG, 0, 20)!!
        assertEquals("Hip Hop", stations.first().mediaMetadata.subtitle)
    }

    @Test
    fun serviceEnablesFullQueueFeedbackVoiceSearchAndSwipeSurvivalForAndroidAuto() {
        if (BuildConfig.IS_AUTOMOTIVE) return
        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val service = controller.get()
            val session = service.onGetSession(localAppController)!!
            val callback = service.createTestLibraryCallback()
            shadowOf(Looper.getMainLooper()).idle()

            // In Shuffle mode without Android Auto, queue is trimmed to neighbors (<= 3).
            AppPreferences(context).playMode = QueuePlayMode.SHUFFLE
            service.refreshQueueAroundCurrent()
            assertTrue(session.player.mediaItemCount <= 3)

            // Connect Android Auto controller.
            val connection = callback.onConnect(session, androidAutoController)
            assertTrue(connection.isAccepted)
            assertTrue(service.isAndroidAutoConnected())
            assertFalse(connection.availablePlayerCommands.contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
            assertTrue(connection.availableSessionCommands.contains(StreamingRadioService.CMD_REFRESH_ARTWORK))
            assertEquals(3, connection.customLayout?.size)
            shadowOf(Looper.getMainLooper()).idle()

            // Full 5-station collection is exposed in Android Auto Queue even in Shuffle mode.
            assertEquals(5, session.player.mediaItemCount)
            AppPreferences(context).playMode = QueuePlayMode.SAVED_ORDER

            // Now Playing shows Artist · Station when ICY metadata arrives.
            val raw = "StreamTitle='Bone Thugs-N-Harmony - East 1999';".toByteArray(Charsets.UTF_8)
            service.metadataCoordinatorForTest().accept(
                Metadata(IcyInfo(raw, "Bone Thugs-N-Harmony - East 1999", null))
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("East 1999", session.player.currentMediaItem?.mediaMetadata?.title)
            assertEquals(
                "Bone Thugs-N-Harmony · Classic FM",
                session.player.currentMediaItem?.mediaMetadata?.subtitle
            )

            // Play-mode toggle flashes feedback on subtitle.
            callback.onCustomCommand(
                session,
                androidAutoController,
                SessionCommand(StreamingRadioService.CMD_ID_MODE_CYCLE, Bundle.EMPTY),
                Bundle.EMPTY
            ).get()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "Play mode: Shuffle",
                session.player.currentMediaItem?.mediaMetadata?.subtitle
            )

            // Favorite toggle flashes feedback on subtitle.
            callback.onCustomCommand(
                session,
                androidAutoController,
                SessionCommand(StreamingRadioService.CMD_ID_STAR_TOGGLE, Bundle.EMPTY),
                Bundle.EMPTY
            ).get()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "Added to Favorites",
                session.player.currentMediaItem?.mediaMetadata?.subtitle
            )

            // Tapping a station inside a playlist from Android Auto switches active collection.
            val secondStation = StationCatalog.get(context).all()[1]
            val playlistScoped = MediaItem.Builder()
                .setMediaId(RadioStation.scopedMediaId(secondStation.sessionItemId, "/playlist/morning"))
                .build()
            callback.onSetMediaItems(session, androidAutoController, listOf(playlistScoped), 0, 0).get()
            assertEquals("/playlist/morning", AppPreferences(context).activeBrowseParent)

            // Voice search matches Favorites and Categories.
            val favQuery = MediaItem.Builder()
                .setRequestMetadata(
                    MediaItem.RequestMetadata.Builder().setSearchQuery("favorites").build()
                )
                .build()
            callback.onSetMediaItems(session, androidAutoController, listOf(favQuery), 0, 0).get()
            assertEquals(StreamingRadioService.ROUTE_STARRED, AppPreferences(context).activeBrowseParent)

            val jazzQuery = MediaItem.Builder()
                .setRequestMetadata(
                    MediaItem.RequestMetadata.Builder().setSearchQuery("Jazz").build()
                )
                .build()
            callback.onSetMediaItems(session, androidAutoController, listOf(jazzQuery), 0, 0).get()
            assertEquals(
                StreamingRadioService.ROUTE_CATEGORY_PREFIX + "Jazz",
                AppPreferences(context).activeBrowseParent
            )

            // Swiping phone app from Recents does NOT stop active Android Auto playback.
            session.player.playWhenReady = true
            service.onTaskRemoved(Intent())
            assertTrue(session.player.playWhenReady)

            // Disconnecting Android Auto restores standard Phone behavior.
            callback.onDisconnected(session, androidAutoController)
            assertFalse(service.isAndroidAutoConnected())
        } finally {
            controller.destroy()
        }
    }
}
