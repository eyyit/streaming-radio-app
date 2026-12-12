package com.impostorlabs.streamingradio.playback

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.NoSampleRenderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.AdditionalAnswers.delegatesTo
import org.mockito.Mockito.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StartupResumptionServiceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var settings: AppPreferences
    private lateinit var catalog: StationCatalog
    private val imported = "/playlist/startup"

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

    @Before
    fun seedPersistedCatalog() {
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
                .put("id", "startup")
                .put("url", sourceUrl)
                .put("name", "Startup")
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
                "#EXTINF:-1,Alpha\nhttps://radio.example/a\n" +
                "#EXTINF:-1,Beta\nhttps://radio.example/b\n"
        )

        settings = AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
            presetOrder = emptyList()
            playMode = QueuePlayMode.SAVED_ORDER
        }
        catalog = newCatalog()
        assertEquals(2, catalog.all().size)
    }

    @After
    fun resetSharedState() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @Test
    fun contextualFirstStationPlayPersistsScopeAcrossColdResume() {
        settings.activeBrowseParent = ""
        val selected = catalog.sourceStations("startup").last()
        withService { _, player, callback, session ->
            val request = MediaItem.Builder()
                .setMediaId(RadioStation.scopedMediaId(selected.sessionItemId, imported))
                .build()
            val result = callback.onSetMediaItems(
                session, localAppController, listOf(request), 0, 0
            ).get()

            assertEquals(imported, AppPreferences(context).activeBrowseParent)
            assertEquals(
                catalog.sourceStations("startup").map {
                    RadioStation.scopedMediaId(it.sessionItemId, imported)
                },
                result.mediaItems.map { it.mediaId }
            )
            assertEquals(
                selected.channelId,
                RadioStation.parseChannelId(result.mediaItems[result.startIndex].mediaId)
            )
            assertFalse(player.playWhenReady)
        }

        settings.historyIds = listOf(selected.channelId)
        catalog = newCatalog()
        assertResume(imported, selected, catalog.sourceStations("startup"))
    }

    @Test
    fun explicitPhonePlaylistSelectionReplacesAnExistingAllStationsScope() {
        settings.activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        val selected = catalog.sourceStations("startup").last()
        withService { _, _, callback, session ->
            val request = MediaItem.Builder()
                .setMediaId(
                    StreamingRadioService.PHONE_SELECTION_PREFIX +
                        RadioStation.scopedMediaId(selected.sessionItemId, imported)
                )
                .build()
            val result = callback.onSetMediaItems(
                session, localAppController, listOf(request), 0, 0
            ).get()

            assertEquals(imported, AppPreferences(context).activeBrowseParent)
            assertEquals(
                RadioStation.scopedMediaId(selected.sessionItemId, imported),
                result.mediaItems[result.startIndex].mediaId
            )
        }
    }

    @Test
    fun coldResumeRestoresAllFavoritesAndImportedWithoutAutoplay() {
        val stations = catalog.all()
        settings.starredIds = setOf(stations.last().channelId)
        for (parent in listOf(
            StreamingRadioService.ROUTE_CATALOG,
            StreamingRadioService.ROUTE_STARRED,
            imported
        )) {
            val members = when (parent) {
                StreamingRadioService.ROUTE_STARRED -> catalog.starred()
                imported -> catalog.sourceStations("startup")
                else -> catalog.all()
            }
            settings.activeBrowseParent = parent
            settings.historyIds = listOf(members.last().channelId)
            catalog = newCatalog()
            assertResume(parent, members.last(), members)
        }
    }

    @Test
    fun missingCollectionFallsBackToCatalogAndEmptyCollectionKeepsRecoverableStation() {
        val selected = catalog.all().last()
        settings.historyIds = listOf(selected.channelId)

        settings.activeBrowseParent = "/playlist/deleted"
        assertResume(StreamingRadioService.ROUTE_CATALOG, selected, catalog.all())

        settings.activeBrowseParent = StreamingRadioService.ROUTE_STARRED
        assertResume(StreamingRadioService.ROUTE_STARRED, selected, listOf(selected))
    }

    @Test
    fun alreadyLoadedStationWinsOverPersistedHistory() {
        val stations = catalog.all()
        settings.activeBrowseParent = imported
        settings.historyIds = listOf(stations.first().channelId)
        withService { _, player, callback, session ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(stations.last().sessionItemId)
                    .setUri(stations.last().streamUri)
                    .build()
            )
            val result = callback.onPlaybackResumption(session, localAppController).get()

            assertEquals(
                stations.last().sessionItemId,
                result.mediaItems[result.startIndex].mediaId
            )
            assertEquals(stations.last().sessionItemId, player.currentMediaItem!!.mediaId)
            assertFalse(player.playWhenReady)
        }
    }

    @Test
    fun shufflePreferenceAndTraversalSurviveFreshServiceAndResumption() {
        val stations = catalog.all()
        settings.activeBrowseParent = imported
        settings.randomStationOrder = true
        settings.historyIds = listOf(stations.first().channelId)
        val state = StationTraversal.Snapshot(
            history = listOf(stations.first().channelId),
            cursor = 0,
            remaining = listOf(stations.last().channelId),
            pool = stations.map { it.channelId }
        )
        seedTraversal(imported, state)

        withService { service, _, _, _ ->
            service.restoreStationTraversal()
            service.saveStationTraversal()
            assertPersistedTraversal(imported, state)
        }
        withService { service, player, callback, session ->
            service.restoreStationTraversal()
            val result = callback.onPlaybackResumption(session, localAppController).get()
            service.saveStationTraversal()

            assertTrue(AppPreferences(context).randomStationOrder)
            assertPersistedTraversal(imported, state)
            assertEquals(
                stations.first().channelId,
                RadioStation.parseChannelId(result.mediaItems[result.startIndex].mediaId)
            )
            assertFalse(player.playWhenReady)
        }
    }

    @Test
    fun collectionChoicePersistsButBrowsingDoesNotChoosePlayback() {
        settings.activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        withService { _, _, callback, session ->
            if (BuildConfig.IS_AUTOMOTIVE) {
                val root = callback.onGetLibraryRoot(session, localAppController, null).get().value!!
                val folders = callback.onGetChildren(
                    session, localAppController, root.mediaId, 0, 100, null
                ).get().value!!
                assertEquals(
                    listOf(
                        StreamingRadioService.ROUTE_CURRENT,
                        StreamingRadioService.ROUTE_LISTS,
                        StreamingRadioService.ROUTE_DISCOVER
                    ),
                    folders.map { it.mediaId }
                )
                assertEquals("All stations", folders.first().mediaMetadata.title?.toString())

                val activeItems = callback.onGetChildren(
                    session, localAppController, StreamingRadioService.ROUTE_CURRENT, 0, 100, null
                ).get().value!!
                assertEquals(catalog.all().size, activeItems.size)
                assertTrue(activeItems.all {
                    it.mediaMetadata.subtitle == null &&
                        it.mediaMetadata.description == null &&
                        it.mediaMetadata.artist == null
                })
            }

            val saved = callback.onGetChildren(
                session, localAppController, StreamingRadioService.ROUTE_LISTS, 0, 100, null
            ).get().value!!.single { it.mediaId == imported }
            assertEquals(true, saved.mediaMetadata.isPlayable)
            callback.onGetChildren(session, localAppController, imported, 0, 100, null).get()
            assertEquals(
                StreamingRadioService.ROUTE_CATALOG,
                AppPreferences(context).activeBrowseParent
            )

            val result = callback.onSetMediaItems(
                session, localAppController, listOf(saved), 0, 0
            ).get()
            assertEquals(imported, AppPreferences(context).activeBrowseParent)
            assertEquals(
                catalog.sourceStations("startup").map {
                    RadioStation.scopedMediaId(it.sessionItemId, imported)
                },
                result.mediaItems.map { it.mediaId }
            )
            assertEquals(0, result.startIndex)

            if (BuildConfig.IS_AUTOMOTIVE) {
                val updatedFolders = callback.onGetChildren(
                    session, localAppController, StreamingRadioService.ROUTE_HOME, 0, 100, null
                ).get().value!!
                assertEquals("Startup", updatedFolders.first().mediaMetadata.title?.toString())
                val updatedActive = callback.onGetChildren(
                    session, localAppController, StreamingRadioService.ROUTE_CURRENT, 0, 100, null
                ).get().value!!
                assertEquals(catalog.sourceStations("startup").size, updatedActive.size)
                assertTrue(updatedActive.all {
                    it.mediaMetadata.subtitle == null &&
                        it.mediaMetadata.description == null &&
                        it.mediaMetadata.artist == null
                })
            }
        }
    }

    @Test
    fun emptyAndMissingChoicesRejectWithoutReplacingCurrentAudio() {
        settings.activeBrowseParent = imported
        withService { _, player, callback, session ->
            val current = catalog.all().first()
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(current.sessionItemId)
                    .setUri(current.streamUri)
                    .build()
            )
            for (parent in listOf(
                StreamingRadioService.ROUTE_STARRED,
                "/playlist/deleted"
            )) {
                val requestId = StreamingRadioService.COLLECTION_PREFIX +
                    if (parent.startsWith("/")) parent else "/$parent"
                val result = callback.onSetMediaItems(
                    session,
                    localAppController,
                    listOf(MediaItem.Builder().setMediaId(requestId).build()),
                    0,
                    0
                )
                assertTrue("An empty collection must fail without clearing playback", result.isDone)
                assertThrows(ExecutionException::class.java) { result.get() }
                assertEquals(current.sessionItemId, player.currentMediaItem!!.mediaId)
                assertEquals(imported, AppPreferences(context).activeBrowseParent)
            }
        }
    }

    @Test
    fun outsideStationAndMembershipRefreshKeepSelectedScopeAndCurrentItem() {
        val stations = catalog.all()
        settings.activeBrowseParent = StreamingRadioService.ROUTE_STARRED
        settings.starredIds = setOf(stations.last().channelId)
        withService { service, player, callback, session ->
            val request = MediaItem.Builder()
                .setMediaId(
                    RadioStation.scopedMediaId(stations.first().sessionItemId, imported)
                )
                .build()
            val result = callback.onSetMediaItems(
                session, localAppController, listOf(request), 0, 0
            ).get()
            assertEquals(
                StreamingRadioService.ROUTE_STARRED,
                AppPreferences(context).activeBrowseParent
            )
            assertEquals(
                stations.map { it.channelId },
                result.mediaItems.map { RadioStation.parseChannelId(it.mediaId) }
            )

            player.setMediaItems(result.mediaItems, result.startIndex, 1234)
            val current = player.currentMediaItem
            settings.starredIds = emptySet()
            service.refreshQueueAroundCurrent()
            assertSame(current, player.currentMediaItem)
            assertEquals(1234L, player.currentPosition)
            assertEquals(1, player.mediaItemCount)

            settings.starredIds = setOf(stations.last().channelId)
            service.refreshQueueAroundCurrent()
            assertSame(current, player.currentMediaItem)
            assertEquals(1234L, player.currentPosition)
            assertEquals(0, player.currentMediaItemIndex)
            assertEquals(
                listOf(
                    stations.first().channelId,
                    stations.last().channelId
                ),
                (0 until player.mediaItemCount).map {
                    RadioStation.parseChannelId(player.getMediaItemAt(it).mediaId)
                }
            )
        }
    }

    @Test
    fun removedPlaylistPrunesNeighborsButKeepsItsCurrentAudio() {
        settings.activeBrowseParent = imported
        val stations = catalog.sourceStations("startup")
        withService { service, player, callback, session ->
            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 0, 1234)
            val current = player.currentMediaItem

            assertTrue(catalog.removePlaylist("startup"))
            assertNotNull(catalog.findById(stations.first().channelId))
            service.refreshQueueAroundCurrent()

            assertSame(current, player.currentMediaItem)
            assertEquals(1234L, player.currentPosition)
            assertEquals(1, player.mediaItemCount)
            assertFalse(player.playWhenReady)
            val resume = callback.onPlaybackResumption(session, localAppController).get()
            assertEquals(
                listOf(stations.first().sessionItemId),
                resume.mediaItems.map { it.mediaId }
            )
            assertEquals(imported, AppPreferences(context).activeBrowseParent)
        }
    }

    @Test
    fun phoneOrderedSkipsStayInsideScopeIncludingWrapAndPrevious() {
        if (BuildConfig.IS_AUTOMOTIVE) return
        val stations = catalog.all()
        settings.activeBrowseParent = StreamingRadioService.ROUTE_STARRED
        settings.starredIds = setOf(stations.last().channelId)
        withService { _, player, _, session ->
            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 0, 0)

            session.player.seekToNext()
            assertEquals(stations.last().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
            session.player.seekToNextMediaItem()
            assertEquals(stations.last().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
            session.player.seekToPrevious()
            assertEquals(stations.last().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
        }
    }

    @Test
    fun wrapperSelectionKeepsBufferingStreamWhileChangingNeighbors() {
        val stations = catalog.all()
        withService { _, player, _, session ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(stations.first().sessionItemId)
                    .setUri(stations.first().streamUri)
                    .build()
            )
            player.prepare()
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            val current = player.currentMediaItem
            val replacement = stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }

            session.player.setMediaItems(replacement, 0, C.TIME_UNSET)

            assertSame(
                "Retained current MediaItem proves no source replacement",
                current,
                player.currentMediaItem
            )
            assertEquals(stations.size, player.mediaItemCount)
            assertFalse("Changing neighbors must preserve paused playback", player.playWhenReady)
        }
    }

    @Test
    fun shuffleSkipsUsePersistedTraversalHistoryAcrossFreshServices() {
        val stations = catalog.all()
        settings.activeBrowseParent = imported
        settings.randomStationOrder = true
        seedTraversal(
            imported,
            StationTraversal.Snapshot(
                listOf(stations.last().channelId),
                0,
                listOf(stations.first().channelId),
                stations.map { it.channelId }
            )
        )

        withService { service, player, _, session ->
            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 1, 0)
            service.restoreStationTraversal()
            session.player.seekToNext()
            assertEquals(stations.first().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
            service.saveStationTraversal()
        }

        withService { service, player, _, session ->
            service.restoreStationTraversal()
            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 0, 0)
            session.player.seekToPreviousMediaItem()
            assertEquals(stations.last().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
        }
    }

    @Test
    fun sessionActivityNeverFallsBackToParkedSettings() {
        val launchClass = if (BuildConfig.IS_AUTOMOTIVE) {
            "com.impostorlabs.streamingradio.automotive.ImpostorPlayerActivity"
        } else {
            "com.impostorlabs.streamingradio.phone.PhoneLibraryActivity"
        }
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        val shadowPm = shadowOf(context.packageManager)
        context.packageManager.queryIntentActivities(launcherIntent, 0).forEach { resolved ->
            val info = resolved.activityInfo ?: return@forEach
            shadowPm.clearIntentFilterForActivity(ComponentName(info.packageName, info.name))
        }
        assertTrue(context.packageManager.queryIntentActivities(launcherIntent, 0).isEmpty())

        val parkedIntent = Intent("com.impostorlabs.streamingradio.OPEN_SETTINGS")
        val settingsResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = context.packageName
                name = "com.impostorlabs.streamingradio.automotive.AutomotiveSettingsActivity"
                exported = true
                applicationInfo = context.applicationInfo
            }
        }
        shadowPm.addResolveInfoForIntent(parkedIntent, settingsResolve)
        shadowPm.addResolveInfoForIntent(Intent(Intent.ACTION_APPLICATION_PREFERENCES), settingsResolve)

        val withoutLauncher = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            withoutLauncher.create()
            val session = withoutLauncher.get().onGetSession(localAppController)
            assertNotNull(session)
            assertNull(session!!.sessionActivity)
        } finally {
            withoutLauncher.destroy()
        }

        shadowPm.addResolveInfoForIntent(
            launcherIntent,
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = context.packageName
                    name = launchClass
                    exported = true
                    applicationInfo = context.applicationInfo
                }
            }
        )

        val withLauncher = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            withLauncher.create()
            val session = withLauncher.get().onGetSession(localAppController)!!
            val pendingIntent = session.sessionActivity
            assertNotNull(pendingIntent)
            val intent = shadowOf(pendingIntent!!).savedIntent
            assertEquals(ComponentName(context.packageName, launchClass), intent.component)
            assertNotEquals(parkedIntent.action, intent.action)
        } finally {
            withLauncher.destroy()
        }
    }

    @Test
    fun sessionSkipsAdvertisedAtFirstLastSingletonAndOutsideCurrent() {
        val stations = catalog.all()
        withService { _, player, _, session ->
            for (members in listOf(stations, listOf(stations.first()))) {
                player.setMediaItems(members.map {
                    MediaItem.Builder()
                        .setMediaId(it.sessionItemId)
                        .setUri(it.streamUri)
                        .build()
                }, 0, 0)
                for (index in members.indices) {
                    player.seekToDefaultPosition(index)
                    for (command in listOf(
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                    )) {
                        assertTrue(
                            "Session must advertise skip $command at $index/${members.size}",
                            session.player.isCommandAvailable(command)
                        )
                    }
                }
            }

            settings.activeBrowseParent = StreamingRadioService.ROUTE_STARRED
            settings.starredIds = setOf(stations.last().channelId)
            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 0, 0)
            assertTrue(session.player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        }
    }

    @Test
    fun shuffleCommandUsesExistingTrustBoundaryAndPreservesFavorites() {
        val stations = catalog.all()
        settings.starredIds = setOf(stations.first().channelId)
        val command = SessionCommand(StreamingRadioService.CMD_ID_SHUFFLE_CYCLE, Bundle.EMPTY)
        withService { _, _, callback, session ->
            val untrustedController = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "untrusted.test", 10, 20, 0, 0, false, Bundle.EMPTY, false
            )
            assertEquals(
                SessionError.ERROR_PERMISSION_DENIED,
                callback.onCustomCommand(session, untrustedController, command, Bundle.EMPTY).get().resultCode
            )
            assertFalse(AppPreferences(context).randomStationOrder)
            assertEquals(
                SessionResult.RESULT_SUCCESS,
                callback.onCustomCommand(session, localAppController, command, Bundle.EMPTY).get().resultCode
            )
            assertTrue(AppPreferences(context).randomStationOrder)
        assertEquals(
            setOf(stations.first().channelId),
            AppPreferences(context).starredIds
        )
        }
    }

    @Test
    fun automotivePhysicalNextPreviousButtonsAdvanceAndRewindStations() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        val stations = catalog.all()
        assertTrue(stations.size >= 2)
        withService { _, player, callback, session ->
            val queue = stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }
            player.setMediaItems(queue, 0, C.TIME_UNSET)
            player.prepare()

            val legacySystem = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "android.media.session.MediaController",
                -1,
                android.os.Process.SYSTEM_UID,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                0,
                false,
                Bundle.EMPTY,
                true
            )
            val nextDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
            )
            val prevDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            )

            assertTrue(callback.onMediaButtonEvent(session, legacySystem, nextDown))
            assertEquals(
                stations[1].channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )

            assertTrue(callback.onMediaButtonEvent(session, legacySystem, prevDown))
            assertEquals(
                stations[0].channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )

            // AAOS CarInputService / MediaButtonReceiver with com.android.car (user 0 SYSTEM_UID)
            // and UNKNOWN_UID (-1) ACTION_MEDIA_BUTTON sentinel + KEYCODE_MEDIA_SKIP_FORWARD/BACKWARD.
            val carInputController = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.android.car",
                -1,
                android.os.Process.SYSTEM_UID,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                0,
                false,
                Bundle.EMPTY,
                true
            )
            val unknownUidMediaButton = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                Intent.ACTION_MEDIA_BUTTON,
                -1,
                -1,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                0,
                false,
                Bundle.EMPTY,
                true
            )
            val skipForwardDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD
                )
            )
            val skipBackwardDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD
                )
            )
            assertTrue(callback.onConnect(session, carInputController).isAccepted)
            assertTrue(callback.onConnect(session, unknownUidMediaButton).isAccepted)
            assertTrue(callback.onMediaButtonEvent(session, carInputController, skipForwardDown))
            assertEquals(
                stations[1].channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )
            assertTrue(callback.onMediaButtonEvent(session, unknownUidMediaButton, skipBackwardDown))
            assertEquals(
                stations[0].channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )
        }
    }

    @Test
    fun automotiveModeCycleUpdatesDescriptionAndFlashesSubtitleWhenPaused() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        val station = catalog.all().first()
        val command = SessionCommand(StreamingRadioService.CMD_ID_MODE_CYCLE, Bundle.EMPTY)
        withService { service, player, callback, session ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(station.sessionItemId)
                    .setUri(station.streamUri)
                    .build()
            )
            player.playWhenReady = false
            service.metadataCoordinatorForTest().stationChanged(station.channelId)
            service.metadataCoordinatorForTest().render(force = true)

            assertEquals(
                SessionResult.RESULT_SUCCESS,
                callback.onCustomCommand(session, localAppController, command, Bundle.EMPTY).get().resultCode
            )
            val updated = player.currentMediaItem!!.mediaMetadata
            assertEquals("Play mode: Shuffle", updated.subtitle?.toString())
            assertTrue(
                "Expected Shuffle in description, got: ${updated.description}",
                updated.description?.toString()?.contains("Shuffle") == true
            )
        }
    }

    @Test
    fun collectionSequenceRetainsBufferingSourceAndPausedState() {
        val station = catalog.all().first()
        withService { _, player, callback, session ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(station.sessionItemId)
                    .setUri(station.streamUri)
                    .build()
            )
            player.prepare()
            var transitions = 0
            player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    transitions++
                }
            })
            val wasPlaying = session.player.playWhenReady
            val result = callback.onSetMediaItems(
                session,
                localAppController,
                listOf(
                    MediaItem.Builder()
                        .setMediaId(StreamingRadioService.COLLECTION_PREFIX + imported)
                        .build()
                ),
                0,
                0
            ).get()

            session.player.setMediaItems(
                result.mediaItems, result.startIndex, result.startPositionMs
            )
            session.player.prepare()
            session.player.playWhenReady = wasPlaying

            assertEquals(0, transitions)
            assertFalse(player.playWhenReady)
            assertEquals(station.sessionItemId, player.currentMediaItem!!.mediaId)
            assertEquals(2, player.mediaItemCount)
        }
    }

    @Test
    fun finiteEofRejoinsStationAndExplicitPlayAndSkipsStillWork() {
        settings.activeBrowseParent = imported
        val stations = catalog.all()
        withFiniteService { finite, wrapper, autoTransitions ->
            var cleanEnds = 0
            finite.addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                        cleanEnds++
                    }
                }
            })
            finite.prepare()
            wrapper.play()

            pumpUntil { cleanEnds > 0 && finite.playWhenReady }
            assertTrue("The source must actually reach EOF", cleanEnds > 0)
            assertEquals(
                "EOF must not choose a neighboring station",
                emptyList<String>(),
                autoTransitions
            )
            assertEquals(stations.first().channelId,
                RadioStation.parseChannelId(finite.currentMediaItem!!.mediaId))
            assertTrue(
                "Clean EOF must rejoin the same station automatically",
                finite.playWhenReady
            )
            wrapper.pause()
            assertFalse("An explicit pause remains authoritative", finite.playWhenReady)
            wrapper.play()
            assertEquals(stations.first().channelId,
                RadioStation.parseChannelId(finite.currentMediaItem!!.mediaId))
            assertTrue(finite.playWhenReady)
            wrapper.seekToNextMediaItem()
            assertEquals(stations.last().channelId,
                RadioStation.parseChannelId(finite.currentMediaItem!!.mediaId))
            wrapper.seekToPrevious()
            assertEquals(stations.first().channelId,
                RadioStation.parseChannelId(finite.currentMediaItem!!.mediaId))
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun phoneEofHasOneRecoveryOwnerAndNeverDuplicatesTheServiceRestart() {
        if (BuildConfig.IS_AUTOMOTIVE) return
        withOwnedEofRecovery { player, events, recovery, state ->
            state.playbackState = Player.STATE_ENDED
            events.onEvents(player, eofEvents())
            assertTrue("The service must defer STATE_ENDED to its coordinator", state.calls.isEmpty())
            recovery.onPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals(StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF, recovery.status)

            state.playWhenReady = false
            events.onPlayWhenReadyChanged(
                false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            )
            assertTrue("The service must also defer the automatic EOF pause", state.calls.isEmpty())
            recovery.onPlayWhenReadyChanged(
                false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            )

            val expected = listOf("stop", "seek", "prepare", "play")
            assertEquals("Only the coordinator may reopen the stream", expected, state.calls)
            events.onEvents(player, eofEvents())
            shadowOf(Looper.getMainLooper()).idleFor(30_000, TimeUnit.MILLISECONDS)
            assertEquals("The earlier ended-state retry must be cancelled", expected, state.calls)
            assertEquals(Player.STATE_READY, player.playbackState)
            assertTrue(player.playWhenReady)
            assertEquals(0, player.currentMediaItemIndex)
            assertEquals(catalog.all().first().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))

            state.calls.clear()
            state.playWhenReady = false
            events.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            recovery.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            state.playbackState = Player.STATE_ENDED
            events.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
            recovery.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
            events.onEvents(player, eofEvents())
            recovery.onPlaybackStateChanged(Player.STATE_ENDED)
            shadowOf(Looper.getMainLooper()).idleFor(30_000, TimeUnit.MILLISECONDS)
            assertTrue("Neither owner may override an explicit pause", state.calls.isEmpty())
            assertFalse(player.playWhenReady)
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun automotiveSingletonRadioCleanEofRecoversAfterBackoff() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        withOwnedEofRecovery { player, events, recovery, state ->
            val stationId = player.currentMediaItem!!.mediaId
            assertEquals(1, player.mediaItemCount)
            assertFalse(player.hasNextMediaItem())
            assertEquals(MediaMetadata.MEDIA_TYPE_RADIO_STATION,
                player.currentMediaItem!!.mediaMetadata.mediaType)

            state.playbackState = Player.STATE_ENDED
            events.onEvents(player, eofEvents())
            recovery.onPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals(StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF, recovery.status)
            assertTrue(state.calls.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(1_499, TimeUnit.MILLISECONDS)
            assertTrue("Clean EOF must respect the retry delay", state.calls.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)

            val expected = listOf("stop", "seek", "prepare", "play")
            assertEquals(expected, state.calls)
            assertEquals("The singleton cannot remain permanently ended",
                Player.STATE_READY, player.playbackState)
            assertTrue(player.playWhenReady)
            assertEquals(stationId, player.currentMediaItem!!.mediaId)
            assertEquals(1, player.mediaItemCount)
            assertEquals(0, player.currentMediaItemIndex)
            assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, recovery.status)
            events.onEvents(player, eofEvents())
            shadowOf(Looper.getMainLooper()).idleFor(30_000, TimeUnit.MILLISECONDS)
            assertEquals("One EOF must cause exactly one recovery", expected, state.calls)
        }
    }

    @Test
    fun ordinaryPauseDoesNotClearTheCurrentConnection() {
        settings.activeBrowseParent = imported
        withFiniteService { finite, wrapper, _ ->
            finite.prepare()
            wrapper.play()
            wrapper.pause()

            assertFalse(finite.playWhenReady)
            assertNotEquals(
                "Only automatic EOF clears the connection",
                Player.STATE_IDLE,
                finite.playbackState
            )
            assertEquals(
                catalog.all().first().channelId,
                RadioStation.parseChannelId(finite.currentMediaItem!!.mediaId)
            )
        }
    }

    @Test
    fun artworkMediaIdTagPreservesStationIdentityAndKeepCurrentStream() {
        val station = catalog.all().first()
        val taggedStation = RadioStation.artworkTaggedMediaId(
            station.sessionItemId, "a".repeat(64)
        )
        val taggedTrack = RadioStation.artworkTaggedMediaId(taggedStation, "b".repeat(64))

        assertNotEquals(station.sessionItemId, taggedStation)
        assertNotEquals(taggedStation, taggedTrack)
        assertEquals(station.channelId, RadioStation.parseChannelId(taggedStation))
        assertEquals(station.channelId, RadioStation.parseChannelId(taggedTrack))
        assertEquals(station.sessionItemId, taggedTrack.substringBefore('#'))

        val scoped = RadioStation.artworkTaggedMediaId(
            RadioStation.scopedMediaId(station.sessionItemId, imported),
            "b".repeat(64)
        )
        assertEquals(station.channelId, RadioStation.parseChannelId(scoped))
        assertEquals(imported, RadioStation.extractScopeParent(scoped))

        withService { _, player, _, session ->
            val taggedItem = MediaItem.Builder()
                .setMediaId(taggedTrack)
                .setUri(station.streamUri)
                .build()
            player.setMediaItem(taggedItem)
            player.prepare()

            session.player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(station.sessionItemId)
                    .setUri(station.streamUri)
                    .build()
            )
            assertEquals(taggedTrack, player.currentMediaItem?.mediaId)

            val queue = catalog.all().map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }
            session.player.setMediaItems(queue, 0, C.TIME_UNSET)
            assertEquals(taggedTrack, player.currentMediaItem?.mediaId)
            assertEquals(catalog.all().size, player.mediaItemCount)
        }
    }

    @Test
    fun automotiveArtworkChangeUpdatesMediaIdWithoutResettingPlaybackState() {
        settings.onlineArtworkEnabled = true
        val station = catalog.all().first()
        val trackArt =
            "content://com.impostorlabs.streamingradio.artwork/track/" +
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef.jpg"
        val announcement = ProgramAnnouncement("Artist - Track", "Artist", "Track")

        withService { service, player, _, _ ->
            val events = service.createTestPlayerListener()
            player.addListener(events)
            try {
                player.setMediaItem(
                    MediaItem.Builder()
                        .setMediaId(station.sessionItemId)
                        .setUri(station.streamUri)
                        .build(),
                    1234L
                )
                player.playWhenReady = true
                player.prepare()

                val coordinator = service.metadataCoordinatorForTest()
                coordinator.stationChanged(station.channelId)
                LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(announcement))
                LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(null))
                coordinator.render(force = true)

                val logoMediaId = player.currentMediaItem!!.mediaId
                val position = player.currentPosition
                val playbackState = player.playbackState
                val playWhenReady = player.playWhenReady
                val itemIndex = player.currentMediaItemIndex
                val itemCount = player.mediaItemCount
                val configuration = player.currentMediaItem!!.localConfiguration

                if (BuildConfig.IS_AUTOMOTIVE) {
                    assertEquals(station.sessionItemId, logoMediaId)
                } else {
                    assertTrue(
                        logoMediaId.startsWith(
                            "${station.sessionItemId}#${RadioStation.ART_FRAGMENT_KEY}="
                        )
                    )
                }
                LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(trackArt))
                coordinator.render(force = true)

                val coverItem = player.currentMediaItem!!
                assertEquals(station.channelId, RadioStation.parseChannelId(coverItem.mediaId))
                assertEquals(trackArt, coverItem.mediaMetadata.artworkUri?.toString())
                assertEquals(trackArt, LivePlaybackHub.snapshot().artworkUri)
                assertEquals(announcement, LivePlaybackHub.snapshot().announcement)
                assertEquals(station.channelId, LivePlaybackHub.snapshot().activeChannelId)
                assertEquals(position, player.currentPosition)
                assertEquals(playbackState, player.playbackState)
                assertEquals(playWhenReady, player.playWhenReady)
                assertEquals(itemIndex, player.currentMediaItemIndex)
                assertEquals(itemCount, player.mediaItemCount)
                assertEquals(configuration, coverItem.localConfiguration)

                assertNotEquals(logoMediaId, coverItem.mediaId)
                assertTrue(coverItem.mediaId.startsWith(
                    "${station.sessionItemId}#${RadioStation.ART_FRAGMENT_KEY}="
                ))

                LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(null))
                coordinator.render(force = true)
                if (BuildConfig.IS_AUTOMOTIVE) {
                    assertEquals(station.sessionItemId, player.currentMediaItem!!.mediaId)
                } else {
                    assertEquals(logoMediaId, player.currentMediaItem!!.mediaId)
                }
                assertNotEquals(
                    trackArt,
                    player.currentMediaItem!!.mediaMetadata.artworkUri?.toString()
                )
                assertEquals(announcement, LivePlaybackHub.snapshot().announcement)
                assertEquals(position, player.currentPosition)
                assertEquals(playbackState, player.playbackState)
                assertEquals(playWhenReady, player.playWhenReady)
            } finally {
                player.removeListener(events)
            }
        }
    }

    @Test
    fun onConnectAndCustomCommandsHonorVerifiedLegacyMediaController() {
        val packageManager = shadowOf(context.packageManager)
        fun installCallerPackage(name: String, uid: Int) {
            packageManager.installPackage(android.content.pm.PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply {
                    packageName = name
                    this.uid = uid
                }
            })
        }

        installCallerPackage("test.system.media", 1000)
        installCallerPackage("test.unprivileged.media", 22001)
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(-1, 1000, android.Manifest.permission.MEDIA_CONTENT_CONTROL)

        fun legacyHostController(name: String, uid: Int) =
            MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                name,
                -1,
                uid,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                0,
                false,
                Bundle.EMPTY,
                true
            )

        val trustedHostController = legacyHostController("test.system.media", 1000)
        val spoofedHostController = legacyHostController("test.unprivileged.media", 1000)
        val unprivilegedHostController = legacyHostController("test.unprivileged.media", 22001)
        assertFalse("Match Media3's legacy button adapter trust flag", trustedHostController.isTrusted)

        withService { _, _, callback, session ->
            val trustedResult = callback.onConnect(session, trustedHostController)
            assertTrue(trustedResult.isAccepted)
            for (command in listOf(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_SET_MEDIA_ITEM
            )) {
                assertTrue(
                    "Verified legacy media controller must receive $command",
                    trustedResult.availablePlayerCommands.contains(command)
                )
            }

            for (untrustedController in listOf(spoofedHostController, unprivilegedHostController)) {
                val result = callback.onConnect(session, untrustedController)
                if (BuildConfig.IS_AUTOMOTIVE) {
                    assertTrue(
                        "AAOS must accept transport-only connections for steering-wheel/3rd-party controllers",
                        result.isAccepted
                    )
                    assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
                    assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_NEXT))
                    assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
                    assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
                    assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_REPEAT_MODE))
                    assertEquals(SessionCommands.EMPTY, result.availableSessionCommands)
                } else {
                    assertFalse(result.isAccepted)
                    assertFalse(
                        result.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE)
                    )
                }
            }

            val command = SessionCommand(
                StreamingRadioService.CMD_ID_SHUFFLE_CYCLE, Bundle.EMPTY
            )
            assertEquals(
                SessionError.ERROR_PERMISSION_DENIED,
                callback.onCustomCommand(
                    session, unprivilegedHostController, command, Bundle.EMPTY
                ).get().resultCode
            )
            assertEquals(
                SessionResult.RESULT_SUCCESS,
                callback.onCustomCommand(
                    session, trustedHostController, command, Bundle.EMPTY
                ).get().resultCode
            )
            assertTrue(AppPreferences(context).randomStationOrder)
        }
    }

    @Test
    fun automotiveRemovesNativeShuffleCommandAndPreparesIdleOrderedSkips() {
        val stations = catalog.all()
        settings.activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        settings.playMode = QueuePlayMode.SAVED_ORDER
        withService { _, player, callback, session ->
            val result = callback.onConnect(session, localAppController)
            assertFalse(
                result.availablePlayerCommands.contains(Player.COMMAND_SET_SHUFFLE_MODE)
            )
            session.player.setShuffleModeEnabled(true)
            assertFalse("Station traversal owns shuffle ordering", player.shuffleModeEnabled)

            player.setMediaItems(stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }, 0, 0)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            player.playWhenReady = true
            session.player.seekToNextMediaItem()

            assertEquals(stations[1].channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
            assertNotEquals(
                "Ordered skip from IDLE must call prepare()",
                Player.STATE_IDLE,
                player.playbackState
            )
        }
    }

    @Test
    fun multiItemSetMediaItemsRemapsStartIndexAndRejectsAllUnresolved() {
        val stations = catalog.all()
        withService { _, _, callback, session ->
            val items = listOf(
                MediaItem.Builder().setMediaId("ch:missing").build(),
                MediaItem.Builder().setMediaId(stations[0].sessionItemId).build(),
                MediaItem.Builder().setMediaId(stations[1].sessionItemId).build()
            )
            val resolved = callback.onSetMediaItems(
                session, localAppController, items, 1, 0
            ).get()
            assertEquals(2, resolved.mediaItems.size)
            assertEquals(0, resolved.startIndex)
            assertEquals(
                stations[0].channelId,
                RadioStation.parseChannelId(resolved.mediaItems[resolved.startIndex].mediaId)
            )

            val allMissing = callback.onSetMediaItems(
                session,
                localAppController,
                listOf(MediaItem.Builder().setMediaId("ch:nope").build()),
                0,
                0
            )
            assertThrows(ExecutionException::class.java) { allMissing.get() }
        }
    }

    @Test
    fun browseRowFavoriteActionUsesAndroidAutoMediaItemExtraUpdatesPresetOrderAndNotifiesBrowse() {
        val stations = catalog.all()
        assertTrue(stations.size >= 2)
        val playing = stations[0]
        val rowStation = stations[1]
        settings.starredIds = emptySet()
        settings.presetOrder = listOf(playing.channelId)

        withService { _, player, callback, session ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(playing.sessionItemId)
                    .setUri(playing.streamUri)
                    .build()
            )
            shadowOf(Looper.getMainLooper()).idle()

            val browseExtras = Bundle().apply {
                putString(
                    "androidx.media.utils.extras.KEY_CUSTOM_BROWSER_ACTION_MEDIA_ITEM_ID",
                    RadioStation.scopedMediaId(
                        rowStation.sessionItemId,
                        StreamingRadioService.ROUTE_CATALOG
                    )
                )
            }
            val addResult = callback.onCustomCommand(
                session,
                localAppController,
                SessionCommand(StreamingRadioService.CMD_ID_STAR_ADD, Bundle.EMPTY),
                browseExtras
            ).get()
            assertEquals(SessionResult.RESULT_SUCCESS, addResult.resultCode)
            assertTrue(
                "Row station must be starred via KEY_CUSTOM_BROWSER_ACTION_MEDIA_ITEM_ID",
                rowStation.channelId in AppPreferences(context).starredIds
            )
            assertFalse(
                "Currently playing station must NOT be starred when row action targets another station",
                playing.channelId in AppPreferences(context).starredIds
            )
            assertEquals(
                listOf(playing.channelId, rowStation.channelId),
                AppPreferences(context).presetOrder
            )

            val removeResult = callback.onCustomCommand(
                session,
                localAppController,
                SessionCommand(StreamingRadioService.CMD_ID_STAR_REMOVE, Bundle.EMPTY),
                browseExtras
            ).get()
            assertEquals(SessionResult.RESULT_SUCCESS, removeResult.resultCode)
            assertFalse(rowStation.channelId in AppPreferences(context).starredIds)
        }
    }

    @Test
    fun emptyVoiceSearchRequestFallsBackToPreferredResumeStation() {
        val expected = catalog.preferredResumeStation()!!
        withService { _, _, callback, session ->
            val emptyVoiceRequest = MediaItem.Builder()
                .setMediaId("")
                .setRequestMetadata(
                    MediaItem.RequestMetadata.Builder()
                        .setSearchQuery("")
                        .build()
                )
                .build()
            val resolved = callback.onSetMediaItems(
                session,
                localAppController,
                listOf(emptyVoiceRequest),
                0,
                0
            ).get()
            assertEquals(
                expected.channelId,
                RadioStation.parseChannelId(resolved.mediaItems[resolved.startIndex].mediaId)
            )
        }
    }

    @Test
    fun artworkPendingStateChangesRefreshSessionCustomLayoutLabel() {
        settings.onlineArtworkEnabled = true
        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val session = controller.get().onGetSession(localAppController)!!
            val expectedTrackArtButton = BuildConfig.IS_AUTOMOTIVE
            if (expectedTrackArtButton) {
                LivePlaybackHub.dispatch(
                    PlaybackSignal.TransportUpdated(
                        requested = true,
                        audible = true,
                        phase = ConnectionPhase.LIVE
                    )
                )
                LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(true))
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(
                    "Pending artwork must label custom button Finding track art…",
                    session.customLayout.any { it.displayName == "Finding track art…" }
                )

                LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(false))
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(
                    "Completed artwork lookup must reset custom button label to Find track art",
                    session.customLayout.any { it.displayName == "Find track art" }
                )
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun coldServiceStartPrimesPreferredStationIdleWithoutAutoplayOrVisit() {
        val expected = catalog.all().first()
        settings.activeBrowseParent = ""
        settings.historyIds = emptyList()

        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val session = controller.get().onGetSession(localAppController)!!
            val player = session.player

            assertNotNull("Cold boot should prime a resumable station", player.currentMediaItem)
            assertEquals(
                expected.channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse("Cold boot priming must never autoplay", player.playWhenReady)
            assertEquals("", AppPreferences(context).activeBrowseParent)
            assertTrue("Cold boot priming must not record a visit", AppPreferences(context).historyIds.isEmpty())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun playOnColdPrimedIdlePlayerPreparesAndStartsPlayback() {
        val stations = catalog.all()
        withService { _, player, _, session ->
            val queue = stations.map {
                MediaItem.Builder()
                    .setMediaId(it.sessionItemId)
                    .setUri(it.streamUri)
                    .build()
            }
            player.setMediaItems(queue, 0, C.TIME_UNSET)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)

            session.player.play()

            assertTrue(player.playWhenReady)
            assertNotEquals(
                "Playing an idle primed station must prepare the player",
                Player.STATE_IDLE,
                player.playbackState
            )
            assertEquals(
                stations.first().channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )
        }
    }

    @Test
    fun threeArgPlaybackResumptionQueryDoesNotMutateBlankScopeUntilPlayback() {
        val expected = catalog.all().first()
        settings.activeBrowseParent = ""
        withService { _, player, callback, session ->
            val queryResult = callback.onPlaybackResumption(
                session,
                localAppController,
                false
            ).get()
            assertEquals(
                expected.channelId,
                RadioStation.parseChannelId(queryResult.mediaItems[queryResult.startIndex].mediaId)
            )
            assertEquals("", AppPreferences(context).activeBrowseParent)
            assertFalse(player.playWhenReady)

            val playResult = callback.onPlaybackResumption(
                session,
                localAppController,
                true
            ).get()
            assertEquals(
                expected.channelId,
                RadioStation.parseChannelId(playResult.mediaItems[playResult.startIndex].mediaId)
            )
            assertEquals(
                StreamingRadioService.ROUTE_CATALOG,
                AppPreferences(context).activeBrowseParent
            )
            assertFalse(player.playWhenReady)
        }
    }

    @Test
    fun coldServiceStartAcceptsPhysicalPlayPauseDialAndStartsPlayback() {
        val expected = catalog.all().first()
        settings.activeBrowseParent = ""
        settings.historyIds = emptyList()

        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val service = controller.get()
            val session = service.onGetSession(localAppController)!!
            val callback = service.createTestLibraryCallback()
            val player = session.player

            assertNotNull("Cold boot must prime a station so AAOS never sees STATE_NONE", player.currentMediaItem)
            assertEquals(
                expected.channelId,
                RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
            )
            assertTrue(player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            assertTrue(player.isCommandAvailable(Player.COMMAND_PREPARE))
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)

            val carInputController = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.android.car",
                -1,
                android.os.Process.SYSTEM_UID,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                0,
                false,
                Bundle.EMPTY,
                true
            )
            val untrustedController = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "untrusted.test",
                10,
                20,
                0,
                0,
                false,
                Bundle.EMPTY,
                false
            )
            val playPauseDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                )
            )
            assertTrue(callback.onConnect(session, carInputController).isAccepted)
            assertFalse(
                "Trusted AAOS play/pause dial must pass through to Media3 default handler",
                callback.onMediaButtonEvent(session, carInputController, playPauseDown)
            )
            session.player.setRepeatMode(Player.REPEAT_MODE_ONE)
            assertEquals(
                "Repeat mode must remain OFF so Next never loops a single station",
                Player.REPEAT_MODE_OFF,
                player.repeatMode
            )

            if (BuildConfig.IS_AUTOMOTIVE) {
                assertFalse(
                    "AAOS must permit play/pause hardware buttons from any controller",
                    callback.onMediaButtonEvent(session, untrustedController, playPauseDown)
                )

                // Steering-wheel Next/Previous contract: OEM SYSTEM_UID and 3rd-party controllers
                // must cycle through distinct stations without repeating the same station.
                val oemSteeringWheel = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    "com.volvocars.carinput",
                    -1,
                    android.os.Process.SYSTEM_UID,
                    MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                    0,
                    false,
                    Bundle.EMPTY,
                    true
                )
                val nextDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    )
                )
                val prevDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,
                        android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    )
                )
                assertTrue(callback.onConnect(session, oemSteeringWheel).isAccepted)
                assertTrue(callback.onConnect(session, untrustedController).isAccepted)

                val firstId = RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
                assertTrue(callback.onMediaButtonEvent(session, oemSteeringWheel, nextDown))
                val secondId = RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
                assertNotEquals("OEM steering-wheel Next must advance to a different station", firstId, secondId)

                assertTrue(callback.onMediaButtonEvent(session, untrustedController, nextDown))
                val thirdId = RadioStation.parseChannelId(player.currentMediaItem!!.mediaId)
                assertNotEquals("3rd-party Next must advance to a different station", secondId, thirdId)

                assertTrue(callback.onMediaButtonEvent(session, oemSteeringWheel, prevDown))
                assertEquals(secondId, RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))

                session.player.seekToNext()
                assertEquals(thirdId, RadioStation.parseChannelId(player.currentMediaItem!!.mediaId))
            } else {
                assertTrue(
                    "Untrusted phone media button caller must remain blocked",
                    callback.onMediaButtonEvent(session, untrustedController, playPauseDown)
                )
            }

            player.play()
            assertTrue("Cold dial play must start playback without opening UI", player.playWhenReady)
            assertNotEquals(Player.STATE_IDLE, player.playbackState)
        } finally {
            controller.destroy()
        }
    }

    private fun assertResume(
        parent: String,
        selected: RadioStation,
        members: List<RadioStation>
    ) {
        withService { _, player, callback, session ->
            val result = callback.onPlaybackResumption(session, localAppController).get()
            assertEquals(
                members.map { RadioStation.scopedMediaId(it.sessionItemId, parent) },
                result.mediaItems.map { it.mediaId }
            )
            assertEquals(
                selected.channelId,
                RadioStation.parseChannelId(result.mediaItems[result.startIndex].mediaId)
            )
            assertEquals(C.TIME_UNSET, result.startPositionMs)
            assertEquals(parent, AppPreferences(context).activeBrowseParent)
            assertFalse(player.playWhenReady)
            assertEquals(0, player.mediaItemCount)
        }
    }

    private fun seedTraversal(parent: String, state: StationTraversal.Snapshot) {
        val encoded = JSONObject()
            .put("parent", parent)
            .put("history", JSONArray(state.history))
            .put("cursor", state.cursor)
            .put("remaining", JSONArray(state.remaining))
            .put("pool", JSONArray(state.pool))
        context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE)
            .edit().putString("state", encoded.toString()).commit()
    }

    private fun assertPersistedTraversal(parent: String, state: StationTraversal.Snapshot) {
        val raw = context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE)
            .getString("state", null)
        assertNotNull(raw)
        val stored = JSONObject(raw!!)
        fun strings(key: String): List<String> {
            val array = stored.getJSONArray(key)
            return (0 until array.length()).map { array.getString(it) }
        }
        assertEquals(parent, stored.getString("parent"))
        assertEquals(state.history, strings("history"))
        assertEquals(state.cursor, stored.getInt("cursor"))
        assertEquals(state.remaining, strings("remaining"))
        assertEquals(state.pool, strings("pool"))
    }

    private fun newCatalog(): StationCatalog {
        StationCatalog.resetForTest()
        return StationCatalog.get(context)
    }

    private fun newPlayer(durationUs: Long): ExoPlayer {
        // Real finite sources retain station IDs without opening audio devices or the network.
        val sources = object : MediaSource.Factory by DefaultMediaSourceFactory(context) {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource =
                SilenceMediaSource(durationUs).apply {
                    updateMediaItem(mediaItem)
                }
        }
        return ExoPlayer.Builder(context)
            .setRenderersFactory { _, _, _, _, _ ->
                arrayOf(object : NoSampleRenderer() {
                    override fun getName() = "FiniteRadioSource"
                    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
                })
            }
            .setMediaSourceFactory(sources)
            .build()
            .apply {
                shuffleModeEnabled = false
                repeatMode = Player.REPEAT_MODE_OFF
                pauseAtEndOfMediaItems = true
            }
    }

    private fun withService(
        durationUs: Long = 60_000_000L,
        block: (
            StreamingRadioService,
            ExoPlayer,
            MediaLibrarySession.Callback,
            MediaLibrarySession
        ) -> Unit
    ) {
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        val service = Robolectric.buildService(StreamingRadioService::class.java).get()
        val player = newPlayer(durationUs)
        val serviceSettings = AppPreferences(context)
        service.bindForTest(
            serviceSettings,
            catalog,
            player,
            SessionMetadataComposer(context, serviceSettings)
        )
        try {
            val callback = service.createTestLibraryCallback()
            val sessionPlayer = ActiveStreamPlayerProxy(player).apply {
                stationNavigation = { delta ->
                    service.navigateStationOrder(delta)
                    true
                }
            }
            val session = MediaLibrarySession.Builder(context, sessionPlayer, callback).build()
            try {
                block(service, player, callback, session)
            } finally {
                session.release()
            }
        } finally {
            service.onDestroy()
        }
    }

    private fun withFiniteService(
        block: (ExoPlayer, Player, List<String>) -> Unit
    ) {
        withService(durationUs = 20_000L) { service, finite, _, session ->
            val events = service.createTestPlayerListener()
            val autoTransitions = mutableListOf<String>()
            val transitions = object : Player.Listener {
                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                        RadioStation.parseChannelId(item?.mediaId)?.let(autoTransitions::add)
                    }
                }
            }
            val recovery = StreamRecoveryCoordinator(context, finite) {}
            finite.addListener(events)
            finite.addListener(transitions)
            try {
                finite.setMediaItems(catalog.all().map {
                    MediaItem.Builder()
                        .setMediaId(it.sessionItemId)
                        .setUri(it.streamUri)
                        .build()
                })
                recovery.start()
                block(finite, session.player, autoTransitions)
            } finally {
                recovery.stop()
                finite.removeListener(transitions)
                finite.removeListener(events)
            }
        }
    }

    private class EofState {
        var playbackState = Player.STATE_READY
        var playWhenReady = true
        val calls = mutableListOf<String>()
    }

    private fun eofEvents() = Player.Events(
        FlagSet.Builder().add(Player.EVENT_PLAYBACK_STATE_CHANGED).build()
    )

    private fun withOwnedEofRecovery(
        block: (ExoPlayer, Player.Listener, StreamRecoveryCoordinator, EofState) -> Unit
    ) {
        withService { service, finite, _, _ ->
            val station = catalog.all().first()
            finite.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(station.sessionItemId)
                    .setUri(station.streamUri)
                    .setMediaMetadata(MediaMetadata.Builder()
                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).build())
                    .build()
            )
            shadowOf(Looper.getMainLooper()).idle()

            // Keep real queue/metadata behavior, but drive transport and time explicitly.
            // No source preparation, playback thread timing or network I/O is involved.
            val state = EofState()
            val player = mock(ExoPlayer::class.java, delegatesTo<ExoPlayer>(finite))
            doAnswer { state.playbackState }.`when`(player).playbackState
            doAnswer { state.playWhenReady }.`when`(player).playWhenReady
            doReturn(false).`when`(player).isPlaying
            doAnswer {
                state.calls += "stop"
                state.playbackState = Player.STATE_IDLE
                null
            }.`when`(player).stop()
            doAnswer { state.calls += "seek"; null }.`when`(player).seekToDefaultPosition()
            doAnswer { state.calls += "indexed seek"; null }
                .`when`(player).seekToDefaultPosition(anyInt())
            doAnswer {
                state.calls += "prepare"
                state.playbackState = Player.STATE_READY
                null
            }.`when`(player).prepare()
            doAnswer {
                state.calls += "play"
                state.playWhenReady = true
                null
            }.`when`(player).play()
            doAnswer { invocation ->
                state.calls += "setPlayWhenReady"
                state.playWhenReady = invocation.getArgument<Boolean>(0)
                null
            }.`when`(player).setPlayWhenReady(anyBoolean())

            val manager = mock(ConnectivityManager::class.java)
            val network = mock(Network::class.java)
            val capabilities = mock(NetworkCapabilities::class.java)
            `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                .thenReturn(true)
            `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                .thenReturn(true)
            `when`(manager.allNetworks).thenReturn(arrayOf(network))
            `when`(manager.getNetworkCapabilities(network)).thenReturn(capabilities)
            val connected = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSystemService(name: String): Any? =
                    if (name == Context.CONNECTIVITY_SERVICE) manager
                    else super.getSystemService(name)
            }

            service.bindForTest(settings, catalog, player, SessionMetadataComposer(context, settings))
            val recovery = StreamRecoveryCoordinator(connected, player) {}
            // Match production ownership; bindForTest deliberately omits a coordinator.
            val field = StreamingRadioService::class.java.getDeclaredField("recovery")
                .apply { isAccessible = true }
            field.set(service, recovery)
            try {
                recovery.start()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(recovery.isKnownOffline)
                state.calls.clear()
                block(player, service.createTestPlayerListener(), recovery, state)
            } finally {
                recovery.stop()
                field.set(service, null)
            }
        }
    }

    @Test
    fun emptyAutomotiveCatalogPutsDiscoverFirstAndProvidesBrowseDirectoryFallback() {
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        StationCatalog.resetForTest()
        catalog = newCatalog()
        assertTrue(catalog.all().isEmpty())

        val harbor = DirectoryLookupClient.DirectoryStation(
            stationUuid = "uuid-harbor",
            name = "Harbor Jazz FM",
            streamUrl = "https://radio.example/harbor-jazz",
            country = "United States",
            tags = "jazz,smooth",
            codec = "AAC",
            bitrateKbps = 128,
            faviconUrl = null,
            votes = 500
        )
        val pacific = DirectoryLookupClient.DirectoryStation(
            stationUuid = "uuid-pacific",
            name = "Pacific Indie Radio",
            streamUrl = "https://radio.example/pacific-indie",
            country = "United States",
            tags = "indie,rock",
            codec = "MP3",
            bitrateKbps = 192,
            faviconUrl = null,
            votes = 400
        )

        withService { service, _, callback, session ->
            service.discoverLoaderForTest = {
                DirectoryLookupClient.StationSearchOutcome.Success(listOf(harbor, pacific))
            }

            if (BuildConfig.IS_AUTOMOTIVE) {
                val root = callback.onGetLibraryRoot(session, localAppController, null).get().value!!
                val folders = callback.onGetChildren(
                    session, localAppController, root.mediaId, 0, 100, null
                ).get().value!!
                assertEquals(
                    listOf(StreamingRadioService.ROUTE_DISCOVER),
                    folders.map { it.mediaId }
                )
                assertEquals("Discover", folders.first().mediaMetadata.title?.toString())
            }

            val discoverFuture = callback.onGetChildren(
                session, localAppController, StreamingRadioService.ROUTE_DISCOVER, 0, 100, null
            )
            pumpUntil { discoverFuture.isDone }
            val discoverItems = discoverFuture.get().value!!
            assertEquals(listOf("Harbor Jazz FM", "Pacific Indie Radio"), discoverItems.map { it.mediaMetadata.title?.toString() })

            val selected = callback.onSetMediaItems(
                session, localAppController, listOf(discoverItems.first()), 0, 0
            ).get()
            assertEquals(2, selected.mediaItems.size)
            assertEquals(0, selected.startIndex)
            assertEquals(harbor.toRadioStation().channelId, RadioStation.parseChannelId(selected.mediaItems[0].mediaId))
            assertNotEquals(StreamingRadioService.ROUTE_DISCOVER, AppPreferences(context).activeBrowseParent)

            val searchHits = callback.onGetSearchResult(
                session, localAppController, "pacific", 0, 20, null
            ).get().value!!
            assertEquals(listOf("Pacific Indie Radio"), searchHits.map { it.mediaMetadata.title?.toString() })

            val starResult = callback.onCustomCommand(
                session,
                localAppController,
                SessionCommand(StreamingRadioService.CMD_ID_STAR_ADD, Bundle.EMPTY),
                Bundle().apply { putString("mediaId", discoverItems.first().mediaId) }
            ).get()
            assertEquals(SessionResult.RESULT_SUCCESS, starResult.resultCode)
            val savedHarbor = catalog.all().single { it.streamUri == harbor.streamUrl }
            assertTrue(savedHarbor.channelId in AppPreferences(context).starredIds)
            assertEquals(listOf(savedHarbor.channelId), catalog.starred().map { it.channelId })

            if (BuildConfig.IS_AUTOMOTIVE) {
                val populatedFolders = callback.onGetChildren(
                    session, localAppController, StreamingRadioService.ROUTE_HOME, 0, 100, null
                ).get().value!!
                assertEquals(
                    listOf(
                        StreamingRadioService.ROUTE_CURRENT,
                        StreamingRadioService.ROUTE_LISTS,
                        StreamingRadioService.ROUTE_DISCOVER
                    ),
                    populatedFolders.map { it.mediaId }
                )
            }
        }
    }

    @Test
    fun offlineEmptyAutomotiveDiscoverReturnsBrowseDirectoryResolutionError() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        StationCatalog.resetForTest()
        catalog = newCatalog()
        assertTrue(catalog.all().isEmpty())

        withService { service, _, callback, session ->
            service.discoverLoaderForTest = { DirectoryLookupClient.StationSearchOutcome.Failure }
            val future = callback.onGetChildren(
                session, localAppController, StreamingRadioService.ROUTE_DISCOVER, 0, 100, null
            )
            pumpUntil { future.isDone }
            val result = future.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, result.resultCode)
            assertTrue(result.value!!.isEmpty())
            val playbackError = service.emptyLibraryPlaybackExceptionForTest()
            assertNotNull(playbackError)
            assertEquals(
                "Browse directory",
                playbackError!!.extras.getString(
                    MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT
                )
            )
        }
    }

    @Test
    fun media3SystemControllerIsTrustedOnAutomotiveWhileThirdPartyRemainsDenied() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        withService { _, _, callback, session ->
            val systemMedia3 = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.android.car",
                1001,
                android.os.Process.SYSTEM_UID,
                1,
                0,
                false,
                Bundle.EMPTY,
                false
            )
            val rootResult = callback.onGetLibraryRoot(session, systemMedia3, null).get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, rootResult.resultCode)

            val untrustedThirdParty = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.example.untrusted",
                2002,
                10_999,
                1,
                0,
                false,
                Bundle.EMPTY,
                false
            )
            val deniedResult = callback.onGetLibraryRoot(session, untrustedThirdParty, null).get()
            assertEquals(SessionError.ERROR_PERMISSION_DENIED, deniedResult.resultCode)
        }
    }

    @Test
    fun orderedSkipStaysInPlaylistOrderAfterRemoteRefreshRotatesSessionTokens() {
        var token = "aaaa1111bbbb2222"
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        StationCatalog.resetForTest()
        val tokenizedCatalog = StationCatalog(context) {
            """
                #EXTM3U
                #EXTINF:-1,Rap & Hip-Hop
                https://radio.example/rap-hip-hop?s=$token
                #EXTINF:-1,Radio Nova
                https://radio.example/radio-nova?s=$token
                #EXTINF:-1,Nova Soul
                https://radio.example/nova-soul?s=$token
            """.trimIndent()
        }
        kotlinx.coroutines.runBlocking {
            tokenizedCatalog.savePlaylist("Hosted", "https://radio.example/playlist.m3u")
        }
        catalog = tokenizedCatalog
        val initial = catalog.all()
        assertEquals(3, initial.size)

        withService { service, player, _, session ->
            val listener = service.createTestPlayerListener()
            player.addListener(listener)
            try {
                // Start playing station #1 (Rap & Hip-Hop) at index 0.
                player.setMediaItems(
                    initial.map {
                        MediaItem.Builder()
                            .setMediaId(it.sessionItemId)
                            .setUri(it.streamUri)
                            .build()
                    },
                    0,
                    0L
                )
                player.prepare()
                player.playWhenReady = true
                shadowOf(Looper.getMainLooper()).idle()

                // Simulate a background refresh rotating ?s= tokens mid-playback.
                token = "cccc3333dddd4444"
                kotlinx.coroutines.runBlocking {
                    assertEquals(1, catalog.refreshPlaylists(force = true))
                }
                service.refreshQueueAroundCurrent()
                shadowOf(Looper.getMainLooper()).idle()

                // Queue must keep 3 unique items in exact playlist order (no prepended duplicate).
                assertEquals(3, player.mediaItemCount)
                assertEquals(0, player.currentMediaItemIndex)
                assertEquals(
                    initial.map { it.channelId },
                    (0 until player.mediaItemCount).map {
                        RadioStation.parseChannelId(player.getMediaItemAt(it).mediaId)
                    }
                )
                assertEquals(
                    "https://radio.example/radio-nova?s=cccc3333dddd4444",
                    player.getMediaItemAt(1).localConfiguration?.uri?.toString()
                )

                // Next must advance to Radio Nova (index 1), then Nova Soul (index 2).
                session.player.seekToNextMediaItem()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(
                    initial[1].channelId,
                    RadioStation.parseChannelId(player.currentMediaItem?.mediaId)
                )
                session.player.seekToNextMediaItem()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(
                    initial[2].channelId,
                    RadioStation.parseChannelId(player.currentMediaItem?.mediaId)
                )
            } finally {
                player.removeListener(listener)
                tokenizedCatalog.close()
            }
        }
    }

    @Test
    fun taskRemovedStopsPhonePlaybackAndPreservesAutomotivePlayback() {
        val station = catalog.all().first()
        withService { service, player, _, _ ->
            player.setMediaItem(
                MediaItem.Builder()
                    .setMediaId(station.sessionItemId)
                    .setUri(station.streamUri)
                    .build()
            )
            player.prepare()
            player.playWhenReady = true
            pumpUntil { player.playbackState == Player.STATE_READY }

            service.onTaskRemoved(Intent())
            shadowOf(Looper.getMainLooper()).idle()

            if (BuildConfig.IS_AUTOMOTIVE) {
                assertTrue(player.playWhenReady)
                assertEquals(Player.STATE_READY, player.playbackState)
                assertFalse(shadowOf(service).isStoppedBySelf)

                player.playWhenReady = false
                service.onTaskRemoved(Intent())
                assertTrue(shadowOf(service).isStoppedBySelf)
            } else {
                assertFalse(player.playWhenReady)
                assertEquals(Player.STATE_IDLE, player.playbackState)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    private fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }
}
