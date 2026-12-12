package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.media3.common.util.UnstableApi
import androidx.mediarouter.app.MediaRouteButton
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneExpandedPlayerTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun offlineEmptyLibrary() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        context.getSharedPreferences("phone_player", Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
        }
    }

    @After fun cleanup() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @Test fun phoneStartsWithoutBundledStations() {
        val catalog = context.assets.open("stations.json").bufferedReader().use { it.readText() }
        assertEquals("Phone app must start with user imports only", 0, org.json.JSONArray(catalog).length())
    }

    @Test fun secondaryActionsStayAboveSeparateReachableTransport() = withPlayer { activity ->
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val screen = root.getChildAt(0)
        val density = activity.resources.displayMetrics.density
        screen.measure(View.MeasureSpec.makeMeasureSpec((390*density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((720*density).toInt(), View.MeasureSpec.EXACTLY))
        screen.layout(0,0,screen.measuredWidth,screen.measuredHeight)
        val actions = screen.findViewWithTag<ViewGroup>("phone_secondary_actions")
        val transport = screen.findViewWithTag<ViewGroup>("phone_primary_transport")
        assertTrue("Secondary actions must precede main transport", actions.bottom <= transport.top)
        assertEquals(3, actions.childCount)
        assertEquals(3, transport.childCount)
        assertTrue("Fixed transport must fit the viewport", transport.bottom <= screen.height)
        descendants(transport).filterIsInstance<ImageButton>().forEach {
            assertTrue("Primary touch width", it.width >= 48*density)
            assertTrue("Primary touch height", it.height >= 48*density)
        }
        val cast = descendants(screen).filterIsInstance<MediaRouteButton>().first()
        assertTrue("Cast route target", cast.width >= 48 * density)
        assertTrue("Cast route target height", cast.height >= 48 * density)
        assertTrue(
            "Cast route state is described",
            cast.contentDescription == "Cast to a device" ||
                cast.contentDescription.toString().startsWith("Cast unavailable:")
        )
        val shuffle = descendants(actions).filterIsInstance<ImageButton>().first {
            it.contentDescription == "Play mode unavailable" }
        assertFalse("Do not silently flip an ineffective play mode preference", shuffle.isEnabled)
    }

    @Test fun hideArtworkChoiceSurvivesActivityRecreationAndCanBeReversed() {
        withPlayer { activity ->
            val hide = descendants(activity.findViewById(android.R.id.content)).first { it.contentDescription == "Hide artwork" }
            hide.performClick()
            assertEquals("Show artwork", hide.contentDescription)
        }
        withPlayer { activity ->
            val views = descendants(activity.findViewById(android.R.id.content))
            assertEquals("Hiding album art must retain the station-image slot", View.VISIBLE,
                views.first { it.contentDescription == "Current track artwork or station image" }.visibility)
            views.first { it.contentDescription == "Show artwork" }.performClick()
            assertEquals(View.VISIBLE, views.first { it.contentDescription == "Current track artwork or station image" }.visibility)
        }
    }

    @Test fun emptyLibraryCannotStartPlaybackOrFavoriteNothing() = withPlayer { activity ->
        val views = descendants(activity.findViewById(android.R.id.content))
        assertFalse(views.first { it.contentDescription == "Play" }.isEnabled)
        assertFalse(views.first { it.contentDescription == "Add station to Favorites" }.isEnabled)
        assertFalse(views.first { it.contentDescription == "Refresh track artwork" }.isEnabled)
        views.first { it.contentDescription == "Restore station library" }.performClick()
        assertTrue(activity.isFinishing)
    }

    @Test fun longPressTrackCopiesArtistAndTitleToClipboard() = withPlayer { activity ->
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        assertTrue(activity.copyTrackMetadataToClipboard("Midnight City", "M83", "Radio Nova"))
        assertEquals("M83 - Midnight City", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertFalse(activity.copyTrackMetadataToClipboard("Add a playlist to start", ""))
        assertFalse(activity.copyTrackMetadataToClipboard("Radio Nova", "", "Radio Nova"))
    }

    @Test fun trackSearchChipsBuildYtMusicAndSpotifyIntentsAndHideWhenNoTrack() = withPlayer { activity ->
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val chipsRow = root.findViewWithTag<View>("phone_track_action_chips")
        assertNotNull(chipsRow)
        assertEquals("Chips must stay invisible when no track is playing", View.INVISIBLE, chipsRow.visibility)
        assertNotNull(root.findViewWithTag<View>("phone_track_chip_copy"))
        assertNotNull(root.findViewWithTag<View>("phone_track_chip_yt_music"))
        assertNotNull(root.findViewWithTag<View>("phone_track_chip_spotify"))

        val ytIntents = activity.buildYouTubeMusicSearchIntents("M83 - Midnight City")
        assertEquals(2, ytIntents.size)
        assertEquals("com.google.android.apps.youtube.music", ytIntents[0].`package`)
        assertEquals("https://music.youtube.com/search?q=M83%20-%20Midnight%20City", ytIntents[0].dataString)
        assertNull(ytIntents[1].`package`)

        val spotifyIntents = activity.buildSpotifySearchIntents("M83 - Midnight City")
        assertEquals(2, spotifyIntents.size)
        assertEquals("com.spotify.music", spotifyIntents[0].`package`)
        assertEquals("spotify:search:M83%20-%20Midnight%20City", spotifyIntents[0].dataString)
        assertEquals("https://open.spotify.com/search/M83%20-%20Midnight%20City", spotifyIntents[1].dataString)
    }

    @Test fun adjacentStationWrapsAtOrderedQueueBoundariesForBigPlayerCoverSwipe() {
        val repo = StationCatalog.get(context)
        repo.saveLocalPlaylist(
            "Ordered",
            """
                #EXTM3U
                #EXTINF:-1,First Station
                https://radio.example/first
                #EXTINF:-1,Middle Station
                https://radio.example/middle
                #EXTINF:-1,Last Station
                https://radio.example/last
            """.trimIndent()
        )
        val stations = repo.all()
        val items = stations.map {
            androidx.media3.common.MediaItem.Builder().setMediaId(it.sessionItemId).build()
        }
        val controller = org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
        org.mockito.Mockito.`when`(controller.mediaItemCount).thenReturn(items.size)
        items.forEachIndexed { i, item ->
            org.mockito.Mockito.`when`(controller.getMediaItemAt(i)).thenReturn(item)
        }
        // At index 0 with REPEAT_MODE_OFF, previousMediaItemIndex is INDEX_UNSET (-1).
        org.mockito.Mockito.`when`(controller.currentMediaItem).thenReturn(items[0])
        org.mockito.Mockito.`when`(controller.currentMediaItemIndex).thenReturn(0)
        org.mockito.Mockito.`when`(controller.nextMediaItemIndex).thenReturn(1)
        org.mockito.Mockito.`when`(controller.previousMediaItemIndex).thenReturn(androidx.media3.common.C.INDEX_UNSET)

        withPlayer { activity ->
            PhonePlaybackActivity::class.java.getDeclaredField("controller")
                .apply { isAccessible = true }.set(activity, controller)
            val adjacentMethod = PhonePlaybackActivity::class.java
                .getDeclaredMethod("adjacentStation", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }

            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(stations[0].channelId))
            val prevAtStart = adjacentMethod.invoke(activity, 1) as? com.impostorlabs.streamingradio.data.RadioStation
            val nextAtStart = adjacentMethod.invoke(activity, -1) as? com.impostorlabs.streamingradio.data.RadioStation
            assertEquals(stations[2].channelId, prevAtStart?.channelId)
            assertEquals(stations[1].channelId, nextAtStart?.channelId)

            // At last index with REPEAT_MODE_OFF, nextMediaItemIndex is INDEX_UNSET (-1).
            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(stations[2].channelId))
            org.mockito.Mockito.`when`(controller.currentMediaItem).thenReturn(items[2])
            org.mockito.Mockito.`when`(controller.currentMediaItemIndex).thenReturn(2)
            org.mockito.Mockito.`when`(controller.nextMediaItemIndex).thenReturn(androidx.media3.common.C.INDEX_UNSET)
            org.mockito.Mockito.`when`(controller.previousMediaItemIndex).thenReturn(1)
            val nextAtEnd = adjacentMethod.invoke(activity, -1) as? com.impostorlabs.streamingradio.data.RadioStation
            assertEquals(stations[0].channelId, nextAtEnd?.channelId)
        }
    }

    private fun withPlayer(check: (PhonePlayerActivity) -> Unit) {
        val host = Robolectric.buildActivity(PhonePlayerActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try { host.create(); check(host.get()) } finally {
            if (host.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) host.destroy()
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
