package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.CatalogSourceKind
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import com.impostorlabs.streamingradio.playback.ProgramAnnouncement
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhonePlaylistUiTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var prefs: AppPreferences
    private lateinit var repo: StationCatalog

    @Before
    fun resetState() {
        Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(
                context,
                com.impostorlabs.streamingradio.playback.StreamingRadioService::class.java
            )
        )
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit().clear()
            .putString("sources", "[]").commit()
        context.getSharedPreferences("phone_player", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
        }
        repo = StationCatalog.get(context)
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @After
    fun clearState() {
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        StationCatalog.resetForTest()
    }

    @Test
    fun playlistAdapterShowsStationUrlEvenWhilePlayingAndLimitsToTwoLines() {
        val station = RadioStation(
            channelId = "kexp",
            title = "KEXP 90.3 FM",
            category = "Playlist",
            streamUri = "https://kexp.streamguys1.com/kexp160.aac",
            artworkLink = "https://logos.example/kexp.png",
            sourceKind = CatalogSourceKind.USER_LIST
        )
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(station.channelId))
        LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(
            ProgramAnnouncement(
                rawText = "Khruangbin - Time (You and I)",
                performer = "Khruangbin",
                trackTitle = "Time (You and I)"
            )
        ))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val adapter = PhoneStationAdapter(host.get(), prefs, repo, showStreamUrl = true) { }
            adapter.update(listOf(station))
            val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
            adapter.onBindViewHolder(holder, 0)

            assertEquals("KEXP 90.3 FM", holder.title.text.toString())
            assertEquals("https://kexp.streamguys1.com/kexp160.aac", holder.subtitle.text.toString())
            assertEquals(View.VISIBLE, holder.subtitle.visibility)
            assertEquals(2, holder.subtitle.maxLines)
            assertEquals(View.VISIBLE, holder.logo.visibility)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun libraryAdapterHidesDefaultPlaylistGenreAndShowsOnlyStationNameUntilPlaying() {
        val playlistStation = RadioStation(
            channelId = "nova",
            title = "Radio Nova",
            category = "Playlist",
            streamUri = "https://novazz.ice.infomaniak.ch/novazz-128.mp3",
            sourceKind = CatalogSourceKind.USER_LIST
        )
        val jazzStation = RadioStation(
            channelId = "wwoz",
            title = "WWOZ",
            category = "Jazz",
            streamUri = "https://wwoz-sc.streamguys1.com/wwoz-hi.mp3",
            sourceKind = CatalogSourceKind.USER_LIST
        )
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val adapter = PhoneStationAdapter(host.get(), prefs, repo) { }
            adapter.update(listOf(playlistStation, jazzStation))
            val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)

            adapter.onBindViewHolder(holder, 0)
            assertEquals("Radio Nova", holder.title.text.toString())
            assertEquals("", holder.subtitle.text.toString())
            assertEquals(View.GONE, holder.subtitle.visibility)

            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(playlistStation.channelId))
            LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(
                ProgramAnnouncement(
                    rawText = "Urge Overkill - Girl, You'll Be A Woman Soon",
                    performer = "Urge Overkill",
                    trackTitle = "Girl, You'll Be A Woman Soon"
                )
            ))
            adapter.onBindViewHolder(holder, 0)
            assertEquals("Girl, You'll Be A Woman Soon — Urge Overkill", holder.subtitle.text.toString())
            assertEquals(View.VISIBLE, holder.subtitle.visibility)

            LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
            adapter.onBindViewHolder(holder, 0)
            assertEquals("", holder.subtitle.text.toString())
            assertEquals(View.GONE, holder.subtitle.visibility)

            adapter.onBindViewHolder(holder, 1)
            assertEquals("WWOZ", holder.title.text.toString())
            assertEquals("Jazz", holder.subtitle.text.toString())
            assertEquals(View.VISIBLE, holder.subtitle.visibility)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun playlistDetailScreenRendersStationStreamUrlInsteadOfPlaylistGenre() {
        val source = repo.saveLocalPlaylist(
            "World Independent Radio",
            "#EXTM3U\n#EXTINF:-1 tvg-logo=\"https://logos.example/kexp.png\",KEXP 90.3 FM\nhttps://kexp.streamguys1.com/kexp160.aac\n"
        )
        val intent = Intent(context, PhonePlaylistActivity::class.java).putExtra("source_id", source.id)
        val controller = Robolectric.buildActivity(PhonePlaylistActivity::class.java, intent)
        controller.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = controller.create().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 1080, 1920)
            val list = descendants(root).filterIsInstance<RecyclerView>().single()
            val texts = descendants(list).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue("Expected station name in playlist view", "KEXP 90.3 FM" in texts)
            assertTrue(
                "Expected station stream URL in playlist view",
                "https://kexp.streamguys1.com/kexp160.aac" in texts
            )
            assertTrue("Must not show 'Playlist' as station subtitle", "Playlist" !in texts)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun playlistsCatalogShowsRefreshButtonOnlyForHostedPlaylists() {
        val hostedId = "pl_hosted_1"
        val localId = "pl_local_1"
        val sources = JSONArray()
            .put(
                JSONObject()
                    .put("id", hostedId)
                    .put("url", "https://radio.example.org/indie.m3u")
                    .put("name", "World Independent Radio")
                    .put("stationCount", 0)
            )
            .put(
                JSONObject()
                    .put("id", localId)
                    .put("url", "local:imported:12345678-1234-1234-1234-1234567890ab")
                    .put("name", "Road Trip Backup")
                    .put("stationCount", 0)
            )
        StationCatalog.resetForTest()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit()
            .putString("sources", sources.toString()).commit()
        repo = StationCatalog.get(context)

        val controller = Robolectric.buildActivity(PhonePlaylistCatalogActivity::class.java)
        controller.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = controller.setup().get()
            val root = activity.findViewById<View>(android.R.id.content)

            val hostedRefresh = root.findViewWithTag<ImageButton>("phone_playlist_refresh_$hostedId")
            val localRefresh = root.findViewWithTag<View>("phone_playlist_refresh_$localId")
            val hostedRemove = root.findViewWithTag<ImageButton>("phone_playlist_remove_$hostedId")
            val localRemove = root.findViewWithTag<ImageButton>("phone_playlist_remove_$localId")
            assertNotNull("Hosted playlist row must show a refresh button on the right", hostedRefresh)
            assertNull("Local import row must not show a refresh button", localRefresh)
            assertNotNull("Hosted playlist row must show a remove button", hostedRemove)
            assertNotNull("Local import row must show a remove button", localRemove)

            val hostedTitle = descendants(root).filterIsInstance<TextView>()
                .single { it.text.toString() == "World Independent Radio" }
            (hostedTitle.parent as View).performClick()
            val opened = Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PhonePlaylistActivity::class.java.name, opened.component?.className)
            assertEquals(hostedId, opened.getStringExtra("source_id"))

            localRemove.performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertNotNull("Clicking remove should open confirmation dialog", dialog)
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(listOf(hostedId), repo.playlists().map { it.id })
            assertNull(root.findViewWithTag<View>("phone_playlist_remove_$localId"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun playlistDetailScreenAllowsRemovingPlaylistWithConfirmation() {
        val source = repo.saveLocalPlaylist(
            "Road Trip Backup",
            "#EXTM3U\n#EXTINF:-1,KEXP 90.3 FM\nhttps://kexp.streamguys1.com/kexp160.aac\n"
        )
        val intent = Intent(context, PhonePlaylistActivity::class.java).putExtra("source_id", source.id)
        val controller = Robolectric.buildActivity(PhonePlaylistActivity::class.java, intent)
        controller.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = controller.create().get()
            val removeButton = activity.findViewById<View>(android.R.id.content)
                .findViewWithTag<android.widget.Button>("phone_playlist_detail_remove")
            assertNotNull("Playlist detail screen must show a Remove playlist button", removeButton)
            assertEquals(View.VISIBLE, removeButton.visibility)

            removeButton.performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
            assertNotNull("Clicking Remove playlist should open confirmation dialog", dialog)
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            assertTrue("Playlist should be removed from repository", repo.playlists().isEmpty())
            assertTrue("Activity should finish after removing playlist", activity.isFinishing)
        } finally {
            controller.destroy()
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) addAll(descendants(view.getChildAt(i)))
        }
    }
}
