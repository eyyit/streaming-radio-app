package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.runBlocking
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.ConnectionPhase
import com.impostorlabs.streamingradio.playback.DecodedAudioSpecs
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import com.impostorlabs.streamingradio.playback.ProgramAnnouncement
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import com.impostorlabs.streamingradio.playback.TuningStage
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneFlowUiTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var prefs: AppPreferences
    private lateinit var repo: StationCatalog

    @Before fun offlineEmptyState() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit().clear().putString("sources", "[]").commit()
        context.getSharedPreferences("phone_player", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_player_gesture_guide", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_help_walkthrough", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("phone_cast_intro_tip", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
        }
        repo = StationCatalog.get(context)
    }

    @After fun cleanup() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @Test fun phoneLauncherForegroundUsesWaveform() {
        val parser = context.resources.getXml(R.drawable.ic_launcher_foreground)
        val android = "http://schemas.android.com/apk/res/android"
        try {
            val paths = mutableListOf<String>()
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "path") {
                    parser.getAttributeValue(android, "pathData")?.let(paths::add)
                }
            }
            assertEquals(
                listOf("M 28,54 L 37,54 L 44,41 L 54,68 L 64,41 L 71,54 L 80,54"),
                paths
            )
        } finally {
            parser.close()
        }
    }

    @Test fun phonePlaybackStatusUsesCurrentStreamEvidence() {
        assertEquals(
            "Connecting…",
            phonePlaybackStatusLabel(
                ConnectionPhase.CONNECTING, hasCurrentStreamFormat = false
            )
        )
        assertEquals(
            "Buffering…",
            phonePlaybackStatusLabel(
                ConnectionPhase.CONNECTING, hasCurrentStreamFormat = true
            )
        )
        assertEquals(
            "Reconnecting…",
            phonePlaybackStatusLabel(
                ConnectionPhase.RECOVERING, hasCurrentStreamFormat = false
            )
        )
        assertEquals(
            "Waiting for network",
            phonePlaybackStatusLabel(
                ConnectionPhase.RECOVERING,
                hasCurrentStreamFormat = false,
                offline = true
            )
        )
        assertEquals(
            "Station unavailable",
            phonePlaybackStatusLabel(
                ConnectionPhase.ERROR, hasCurrentStreamFormat = false
            )
        )
        assertNull(phonePlaybackStatusLabel(ConnectionPhase.IDLE, hasCurrentStreamFormat = false))
        assertNull(phonePlaybackStatusLabel(ConnectionPhase.LIVE, hasCurrentStreamFormat = true))

        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("phone-status-a"))
        LivePlaybackHub.dispatch(PlaybackSignal.AudioSpecsUpdated(
            DecodedAudioSpecs(
                channels = 2,
                sampleRateHz = 44100,
                bitrateKbps = 128,
                formatName = "MP3"
            )
        ))
        assertNotNull(LivePlaybackHub.snapshot().audioSpecs)
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("phone-status-b"))
        assertNull("A prior station's decoder format must not end the new station's connecting state",
            LivePlaybackHub.snapshot().audioSpecs)
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(null))
    }

    @Test fun libraryStatusFloatsAboveTheDockWithoutMovingTheList() {
        fun layoutAt(state: ConnectionPhase, label: String): List<Rect> {
            LivePlaybackHub.dispatch(PlaybackSignal.TransportUpdated(
                requested = state != ConnectionPhase.IDLE,
                audible = state == ConnectionPhase.LIVE,
                phase = state
            ))
            var layout = emptyList<Rect>()
            withActivity(PhoneLibraryActivity::class.java) { _, root ->
                measureCompact(root)
                val status = root.findViewWithTag<TextView>("phone_playback_status")
                val dock = root.findViewWithTag<View>("phone_secondary_actions")
                val list = descendants(root).filterIsInstance<RecyclerView>().single()
                assertEquals(label, status.text.toString())
                assertEquals(if (label.isEmpty()) View.INVISIBLE else View.VISIBLE, status.visibility)
                assertTrue(absoluteTop(status) + status.height < absoluteTop(dock))
                layout = listOf(list, dock).map { view ->
                    Rect(view.left, absoluteTop(view), view.right, absoluteTop(view) + view.height)
                }
            }
            return layout
        }
        try {
            val idle = layoutAt(ConnectionPhase.IDLE, "")
            assertEquals(idle, layoutAt(ConnectionPhase.CONNECTING, "Connecting…"))
            LivePlaybackHub.dispatch(PlaybackSignal.AudioSpecsUpdated(
                DecodedAudioSpecs(
                    channels = 2,
                    sampleRateHz = 44100,
                    bitrateKbps = 128,
                    formatName = "MP3"
                )
            ))
            assertEquals(idle, layoutAt(ConnectionPhase.CONNECTING, "Buffering…"))
        } finally {
            LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        }
    }

    @Test fun phoneSettingsOpensTheBundledPrivacyPolicy() {
        val host = Robolectric.buildActivity(PhoneSettingsActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val content = activity.findViewById<View>(android.R.id.content)
            val privacyLabel = descendants(content).filterIsInstance<TextView>()
                .firstOrNull { it.text.toString() == "Privacy policy" }
            assertNotNull("Phone Settings must expose its privacy policy", privacyLabel)
            var clickable: View? = privacyLabel
            while (clickable != null && !clickable.isClickable) {
                clickable = clickable.parent as? View
            }
            assertNotNull("Privacy policy row must be clickable", clickable)
            assertTrue(clickable!!.performClick())
            val dialog = ShadowDialog.getLatestDialog()
            val shown = dialog.findViewById<TextView>(android.R.id.message).text.toString()
            val bundled = activity.assets.open("legal/privacy-policy.txt")
                .bufferedReader().use { it.readText() }
            assertEquals(bundled, shown)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun phonePlayModeAndSessionShuffleDrawablesResolveToVectorAssets() {
        val drawableIds = listOf(
            R.drawable.ic_play_mode_ordered_phone,
            R.drawable.ic_play_mode_shuffle_phone,
            R.drawable.ic_play_mode_most_listened_phone,
            R.drawable.ic_session_shuffle_on,
            R.drawable.ic_session_shuffle_off
        )
        drawableIds.forEach { resId ->
            assertNotNull("Expected vector drawable resource $resId to resolve", context.getDrawable(resId))
        }
    }

    @Test fun browsingFavoritesKeepsPlaybackScopeAndPlaylistsOpenFromSettings() {
        runBlocking { repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n#EXTINF:-1,Beta\nhttps://radio.example/b\n") }
        val chosen = "/playlist/${repo.playlists().single().id}"
        prefs.activeBrowseParent = chosen
        val current = repo.all().first()
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(current.channelId))
        withActivity(PhoneLibraryActivity::class.java) { activity, root ->
            descendants(root).filterIsInstance<Button>().single { it.text == "Favorites" }.performClick()
            assertEquals(chosen, AppPreferences(context).activeBrowseParent)
            assertEquals(current.channelId, LivePlaybackHub.snapshot().activeChannelId)
            assertEquals(0, descendants(root).filterIsInstance<RecyclerView>().single().adapter!!.itemCount)
            assertFalse(descendants(root).filterIsInstance<Button>().any { it.text == "Playlists" })
            assertTrue(descendants(root).filterIsInstance<TextView>().any { it.text == "Playing from: Test list" })
            descendants(root).first { it.contentDescription == "Choose playback collection" }.performClick()
            val chooser = root.findViewWithTag<View>("phone_collection_chooser")
            assertEquals(
                listOf("All stations", "Favorites", "Test list", "Play mode: Saved order", "Play mode: Shuffle"),
                descendants(chooser)
                    .mapNotNull { it.contentDescription?.toString()?.substringBefore(", ") }
                    .filter { it.isNotBlank() }
            )
            assertFalse(activity.isFinishing)
        }
        withActivity(PhoneSettingsActivity::class.java) { activity, root ->
            val playlists = descendants(root).filterIsInstance<TextView>().single { it.text == "Playlists" }
            (playlists.parent as View).performClick()
            val destination = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PhonePlaylistCatalogActivity::class.java.name, destination.component?.className)
            assertEquals(chosen, AppPreferences(context).activeBrowseParent)
            assertEquals(current.channelId, LivePlaybackHub.snapshot().activeChannelId)
        }
    }

    @Test fun phoneSettingsTogglesListeningTimeStationSort() {
        runBlocking {
            repo.saveLocalPlaylist(
                "Test list",
                "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n#EXTINF:-1,Beta\nhttps://radio.example/b\n"
            )
        }
        val initial = repo.all()
        prefs.addListeningTimeMs(initial[1].channelId, 60_000L)
        assertFalse(prefs.mostListenedModeEnabled)
        assertEquals(QueuePlayMode.SAVED_ORDER, prefs.playMode)
        withActivity(PhoneSettingsActivity::class.java) { _, root ->
            val enableSwitch = descendants(root).filterIsInstance<android.widget.Switch>()
                .single { it.contentDescription == "Enable Most listened mode" }
            enableSwitch.isChecked = true
            assertTrue(AppPreferences(context).mostListenedModeEnabled)
            assertEquals(QueuePlayMode.SAVED_ORDER, AppPreferences(context).playMode)
            assertEquals(initial.map { it.channelId }, repo.all().map { it.channelId })
        }
        withActivity(PhoneLibraryActivity::class.java) { _, root ->
            descendants(root).first { it.contentDescription == "Choose playback collection" }.performClick()
            val mostListenedRow = descendants(root).first {
                it.contentDescription?.toString()?.startsWith("Play mode: Most listened") == true
            }
            mostListenedRow.performClick()
            assertEquals(QueuePlayMode.MOST_LISTENED, AppPreferences(context).playMode)
        }
        assertEquals(listOf("Beta", "Alpha"), repo.all().map { it.title })
    }

    @Test fun emptyCollectionSelectionKeepsCurrentStationAndScope() {
        runBlocking { repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n") }
        prefs.activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        val current = repo.all().single()
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(current.channelId))
        withActivity(PhoneLibraryActivity::class.java) { _, root ->
            descendants(root).first { it.contentDescription == "Choose playback collection" }.performClick()
            val favoriteChoice = descendants(root).first { it.contentDescription?.toString()?.startsWith("Favorites, 0 stations") == true }
            favoriteChoice.performClick()
            assertEquals(StreamingRadioService.ROUTE_CATALOG, AppPreferences(context).activeBrowseParent)
            assertEquals(current.channelId, LivePlaybackHub.snapshot().activeChannelId)
            assertEquals(View.VISIBLE, root.findViewWithTag<View>("phone_collection_chooser").visibility)
        }
    }

    @Test fun libraryAndImportExposeSameSingleAssetDock() {
        listOf(PhoneLibraryActivity::class.java, PhonePlayerActivity::class.java, PhoneImportActivity::class.java,
            PhonePlaylistActivity::class.java).forEach { type ->
            withActivity(type) { _, root ->
                assertEquals(1, descendants(root).count { it.tag == "phone_locked_a_shuffle" })
                assertEquals(1, descendants(root).count { it.tag == "phone_secondary_actions" })
                assertEquals(1, descendants(root).count { it.tag == "phone_primary_transport" })
                val image = root.findViewWithTag<ImageView>("phone_locked_a_shuffle")
                assertNull("Bitmap asset must not be theme-tinted", image.imageTintList)
                val label = (image.parent as ViewGroup).getChildAt(1) as? TextView
                if (label != null) assertEquals("Saved order", label.text.toString())
            }
        }
    }

    @Test fun phoneDockPlayModeCaptionReflectsActiveMode() {
        prefs.mostListenedModeEnabled = true
        for (mode in listOf(
            QueuePlayMode.SAVED_ORDER,
            QueuePlayMode.MOST_LISTENED,
            QueuePlayMode.SHUFFLE
        )) {
            prefs.playMode = mode
            withActivity(PhoneLibraryActivity::class.java) { _, root ->
                val image = root.findViewWithTag<ImageView>("phone_locked_a_shuffle")
                val label = (image.parent as ViewGroup).getChildAt(1) as TextView
                assertEquals(mode.label, label.text.toString())
                assertEquals(PhoneUi.TEXT, label.currentTextColor)
                assertNull(image.imageTintList)
            }
        }
    }

    @Test fun transportRemainsBelowActionsAtCompactPhoneSize() {
        listOf(PhoneLibraryActivity::class.java, PhonePlayerActivity::class.java, PhoneImportActivity::class.java).forEach { type ->
            withActivity(type) { _, root ->
                val density = context.resources.displayMetrics.density
                val width = (320 * density).toInt(); val height = (568 * density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val secondary = root.findViewWithTag<View>("phone_secondary_actions")
                val transport = root.findViewWithTag<View>("phone_primary_transport")
                assertTrue(absoluteTop(secondary) + secondary.height <= absoluteTop(transport))
                assertTrue("Transport must fit ${type.simpleName}", absoluteTop(transport) + transport.height <= height)
            }
        }
    }

    @Test fun largeTextLibraryTabsCanBeReachedAboveDock() {
        runBlocking { repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n") }
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            withActivity(PhoneLibraryActivity::class.java) { activity, root ->
                assertEquals(1.8f, activity.resources.configuration.fontScale, .01f)
                measureCompact(root)
                val tab = descendants(root).filterIsInstance<Button>().single { it.text == "All stations" }
                tab.requestRectangleOnScreen(Rect(0, 0, tab.width, tab.height), true)
                val dock = root.findViewWithTag<View>("phone_secondary_actions")
                assertTrue("Large-text browse controls must remain reachable without overlapping the dock",
                    absoluteTop(tab) + tab.height <= absoluteTop(dock))
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun freshInstallEmptyLibraryShowsWelcomeCardAndOpensImportAndSettings() {
        withActivity(PhoneLibraryActivity::class.java) { activity, root ->
            measureCompact(root)
            val welcome = root.findViewWithTag<View>("phone_library_empty_welcome")
            assertEquals(View.VISIBLE, welcome.visibility)
            val addBtn = root.findViewWithTag<Button>("phone_empty_add_playlist_btn")
            val manageBtn = root.findViewWithTag<Button>("phone_empty_manage_settings_btn")
            assertEquals("+ Add Playlist", addBtn.text.toString())
            assertTrue(addBtn.performClick())
            assertEquals(
                PhoneImportActivity::class.java.name,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity.component?.className
            )
            assertTrue(manageBtn.performClick())
            assertEquals(
                PhonePlaylistCatalogActivity::class.java.name,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity.component?.className
            )
        }
        withActivity(PhoneImportActivity::class.java) { _, root ->
            val banner = root.findViewWithTag<View>("phone_import_welcome_banner")
            assertEquals(View.VISIBLE, banner.visibility)
        }
    }

    @Test fun largeTextEmptyWelcomeCardFitsAboveDock() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            withActivity(PhoneLibraryActivity::class.java) { activity, root ->
                assertEquals(1.8f, activity.resources.configuration.fontScale, .01f)
                measureCompact(root)
                val welcome = root.findViewWithTag<View>("phone_library_empty_welcome")
                val dock = root.findViewWithTag<View>("phone_secondary_actions")
                assertEquals(View.VISIBLE, welcome.visibility)
                assertTrue(
                    "Empty welcome card scroll container must stay above the dock at 1.8x font scale",
                    absoluteTop(welcome) + welcome.height <= absoluteTop(dock)
                )
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun helpWalkthroughRunsAfterFirstPlaylistPersistsAndReplaysFromSettings() {
        fun visitLibrary(check: (PhoneLibraryActivity, ViewGroup) -> Unit) {
            val host = Robolectric.buildActivity(PhoneLibraryActivity::class.java)
            host.get().setTheme(R.style.Theme_StreamingRadioPhone)
            try {
                val activity = host.setup().get()
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                measureCompact(root)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(80, java.util.concurrent.TimeUnit.MILLISECONDS)
                measureCompact(root)
                check(activity, root)
            } finally {
                host.pause().stop().destroy()
            }
        }

        // 1. Fresh install (0 playlists): walkthrough must NOT fire on top of empty library welcome card!
        visitLibrary { _, root ->
            assertFalse(descendants(root).any { it is PhoneHelpWalkthroughOverlay })
            assertEquals(View.VISIBLE, root.findViewWithTag<View>("phone_library_empty_welcome").visibility)
        }

        // 2. After adding first playlist: 2-step walkthrough fires automatically!
        runBlocking {
            repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Night Signal\nhttps://radio.example/a\n")
        }
        visitLibrary { _, root ->
            val overlay = descendants(root).filterIsInstance<PhoneHelpWalkthroughOverlay>().single()
            val badge = overlay.findViewWithTag<TextView>("phone_walkthrough_step_badge")
            assertEquals("1 of 2", badge.text.toString())
            // Pause without clicking Skip/Start listening must NOT falsely mark completed.
        }
        assertFalse(PhoneHelpWalkthrough.isCompleted(context))

        // 3. Reopening Library shows walkthrough again; stepping Next -> Start listening marks completed.
        visitLibrary { _, root ->
            val overlay = descendants(root).filterIsInstance<PhoneHelpWalkthroughOverlay>().single()
            assertTrue(overlay.findViewWithTag<Button>("phone_walkthrough_next_btn").performClick())
            assertEquals("2 of 2", overlay.findViewWithTag<TextView>("phone_walkthrough_step_badge").text.toString())
            assertTrue(overlay.findViewWithTag<Button>("phone_walkthrough_done_btn").performClick())
            assertFalse(descendants(root).any { it is PhoneHelpWalkthroughOverlay })
        }
        assertTrue(PhoneHelpWalkthrough.isCompleted(context))

        // 4. Subsequent visits stay clean.
        visitLibrary { _, root ->
            assertFalse(descendants(root).any { it is PhoneHelpWalkthroughOverlay })
        }

        // 5. Tapping Quick guide in Settings queues replay and brings walkthrough back cleanly.
        withActivity(PhoneSettingsActivity::class.java) { activity, root ->
            val quickGuide = root.findViewWithTag<View>("phone_settings_quick_guide_row")
            assertNotNull(quickGuide)
            assertTrue(quickGuide.performClick())
            assertTrue(PhoneHelpWalkthrough.hasPendingReplay(context))
            assertEquals(
                PhoneLibraryActivity::class.java.name,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity.component?.className
            )
            assertTrue(activity.isFinishing)
        }
        visitLibrary { _, root ->
            assertTrue(descendants(root).any { it is PhoneHelpWalkthroughOverlay })
            assertFalse(PhoneHelpWalkthrough.hasPendingReplay(context))
        }
    }

    @Test fun largeTextImportHeadingIsNotClipped() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            withActivity(PhoneImportActivity::class.java) { activity, root ->
                assertEquals(1.8f, activity.resources.configuration.fontScale, .01f)
                measureCompact(root)
                val heading = descendants(root).filterIsInstance<TextView>().single { it !is Button && it.text == "Add playlist" }
                val layout = heading.layout
                assertNotNull(layout)
                assertTrue("Import heading must grow for system text size",
                    layout.getLineBottom(layout.lineCount - 1) + heading.compoundPaddingBottom <= heading.height)
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun compactLibraryKeepsAStationRowVisibleAtNormalAndLargeText() {
        runBlocking { repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,A station with a descriptive name\nhttps://radio.example/a\n") }
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(repo.all().single().channelId))
        for (scale in listOf(1f, 1.8f)) {
            RuntimeEnvironment.setFontScale(scale)
            try {
                withActivity(PhoneLibraryActivity::class.java) { activity, root ->
                    assertEquals(scale, activity.resources.configuration.fontScale, .01f)
                    measureCompact(root)
                    val list = descendants(root).filterIsInstance<RecyclerView>().single()
                    assertTrue("A station row must remain visible at font scale $scale; list height=${list.height}",
                        list.height >= (72 * activity.resources.displayMetrics.density).toInt())
                }
            } finally { RuntimeEnvironment.setFontScale(1f) }
        }
    }

    @Test fun phoneBrandAndArtworkSlotStayStableWhenAlbumArtIsHidden() {
        assertEquals("Streaming Radio", context.getString(R.string.app_name))
        context.getSharedPreferences("phone_player", Context.MODE_PRIVATE).edit().putBoolean("hide_art", true).commit()
        withActivity(PhonePlayerActivity::class.java) { _, root ->
            val art = descendants(root).filterIsInstance<ImageView>().single {
                it.contentDescription == "Current track artwork or station image"
            }
            assertEquals(View.VISIBLE, art.visibility)
            art.measure(View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            assertEquals("The artwork frame must be square on wide phones", art.measuredWidth, art.measuredHeight)
        }
    }

    @Test fun playerGuideWaitsForAStationAndStaysDismissedAcrossPlayerVisits() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        fun visit(check: (ViewGroup) -> Unit) {
            val host = Robolectric.buildActivity(PhonePlayerActivity::class.java)
            host.get().setTheme(R.style.Theme_StreamingRadioPhone)
            try {
                val activity = host.setup().get()
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                measureCompact(root)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(80, java.util.concurrent.TimeUnit.MILLISECONDS)
                measureCompact(root)
                check(root)
            } finally {
                host.pause().stop().destroy()
            }
        }

        visit { root -> assertFalse(descendants(root).any { it is PhonePlayerGestureGuide }) }

        runBlocking {
            repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Night Signal\nhttps://radio.example/a\n")
        }
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(repo.all().single().channelId))
        visit { root ->
            val guide = descendants(root).filterIsInstance<PhonePlayerGestureGuide>().single()
            val gotIt = descendants(guide).filterIsInstance<Button>().single { it.text == "Got it" }
            assertTrue(gotIt.performClick())
            assertFalse(descendants(root).any { it is PhonePlayerGestureGuide })
        }
        visit { root -> assertFalse(descendants(root).any { it is PhonePlayerGestureGuide }) }
    }

    @Test fun playerMetadataHasBoundedLinesWithoutShrinkingText() {
        withActivity(PhonePlayerActivity::class.java) { _, root ->
            val texts = descendants(root).filterIsInstance<TextView>()
            val title = texts.single { it.text == "Add a playlist to start" }
            assertEquals(2, title.maxLines)
            assertEquals(android.text.TextUtils.TruncateAt.END, title.ellipsize)
            val artist = texts.single { kotlin.math.abs(it.textSize / context.resources.displayMetrics.scaledDensity - 22f) < .1f }
            assertEquals(1, artist.maxLines)
            assertEquals(android.text.TextUtils.TruncateAt.END, artist.ellipsize)
        }
    }

    @Test fun expandedCoverSizeStaysStableWhenMetadataChangesLineCount() {
        withActivity(PhonePlayerActivity::class.java) { activity, root ->
            val width = View.MeasureSpec.makeMeasureSpec(PhoneUi.dp(activity, 360), View.MeasureSpec.EXACTLY)
            val height = View.MeasureSpec.makeMeasureSpec(PhoneUi.dp(activity, 560), View.MeasureSpec.EXACTLY)
            val art = descendants(root).filterIsInstance<ImageView>().single {
                it.contentDescription == "Current track artwork or station image"
            }
            val title = descendants(root).filterIsInstance<TextView>().single { it.text == "Add a playlist to start" }
            title.text = "Short title"
            root.measure(width, height)
            val short = art.measuredWidth
            title.text = "A title long enough to wrap onto the second line on this narrow phone"
            root.measure(width, height)
            assertTrue(short > 0)
            assertEquals(short, art.measuredWidth)
            assertEquals(short, art.measuredHeight)
        }
    }

    @Test fun joiningStationKeepsItsArtworkFallbackVisible() {
        runBlocking {
            repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Night Signal\nhttps://radio.example/a\n")
        }
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(repo.all().single().channelId))
        LivePlaybackHub.dispatch(PlaybackSignal.TransportUpdated(
            requested = true,
            audible = false,
            phase = ConnectionPhase.CONNECTING
        ))
        val host = Robolectric.buildActivity(PhonePlayerActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.create().get()
            (activity.lifecycle as androidx.lifecycle.LifecycleRegistry).currentState = Lifecycle.State.STARTED
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val art = descendants(activity.findViewById(android.R.id.content)).filterIsInstance<ImageView>()
                .single { it.contentDescription == "Current track artwork or station image" }
            assertTrue(LivePlaybackHub.snapshot().isArtworkPending())
            assertEquals(TuningStage.TUNING, LivePlaybackHub.snapshot().tuningStage)
            assertEquals("station-initials:NS", art.drawable.toString())
        } finally {
            (host.get().lifecycle as androidx.lifecycle.LifecycleRegistry).currentState = Lifecycle.State.CREATED
            host.destroy()
            LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        }
    }

    @Test fun coverWheelHoldsStationDetailsUntilTheFaceSettles() {
        val cover = PhoneCarouselArtwork(context)
        val title = TextView(context).apply { text = "Previous station" }
        val artist = TextView(context).apply { visibility = View.GONE }
        cover.attachDetails(title, artist)
        cover.setPanelMoving(true)
        cover.displayDetails { title.text = "Intermediate update" }
        cover.displayDetails { title.text = "Incoming station" }
        assertEquals(View.INVISIBLE, title.visibility)
        assertEquals("Previous station", title.text)
        assertEquals(View.GONE, artist.visibility)
        cover.setPanelMoving(false)
        assertEquals(View.VISIBLE, title.visibility)
        assertEquals("Incoming station", title.text)
        assertEquals(View.GONE, artist.visibility)
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun aNewDragTakesOverWhileThePreviousStationTurnIsSettling() {
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val root = android.widget.FrameLayout(host.get())
            val cover = PhoneCarouselArtwork(host.get())
            host.get().setContentView(root)
            root.addView(cover, 160, 160)
            measureCompact(root)
            val red = android.graphics.Color.RED
            val green = android.graphics.Color.GREEN
            val blue = android.graphics.Color.BLUE
            fun fill(color: Int) = android.graphics.drawable.ColorDrawable(color)
            cover.setImageDrawable(fill(red))
            cover.stationChanged("first", "First", enabled = true)
            cover.stationChanged("second", "Second", enabled = true)
            cover.setImageDrawable(fill(green))
            assertTrue(cover.isMoving)

            cover.setAdjacentPreview(1, "third", fill(blue))
            cover.drag(160f, enabled = true)
            val frame = android.graphics.Bitmap.createBitmap(
                root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            host.get().window.decorView.draw(android.graphics.Canvas(frame))
            assertEquals("The new incoming face follows the finger immediately", blue, frame.getPixel(80, 80))
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun expandedArtworkFacesStayConnectedAcrossBothDragDirections() {
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val root = android.widget.FrameLayout(host.get()).apply {
                setBackgroundColor(android.graphics.Color.BLACK)
            }
            val cover = PhoneCarouselArtwork(host.get(), square = true).apply {
                useExpandedViewport(root)
                setImageDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.RED))
            }
            host.get().setContentView(root)
            root.addView(cover, android.widget.FrameLayout.LayoutParams(120, 120).apply {
                leftMargin = 100
                topMargin = 180
            })
            measureCompact(root)
            cover.stationChanged("current", "Current", enabled = true)
            val decor = host.get().window.decorView
            val decorLocation = IntArray(2)
            val rootLocation = IntArray(2)
            val coverLocation = IntArray(2)
            decor.getLocationOnScreen(decorLocation)
            root.getLocationOnScreen(rootLocation)
            cover.getLocationOnScreen(coverLocation)
            val frame = android.graphics.Bitmap.createBitmap(
                decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            val canvas = android.graphics.Canvas(frame)
            val y = coverLocation[1] - decorLocation[1] + cover.height / 2
            val red = android.graphics.Color.RED
            val blue = android.graphics.Color.BLUE
            for (direction in listOf(-1, 1)) {
                for (progress in listOf(0.25f, 0.5f, 0.75f)) {
                    cover.setAdjacentPreview(direction, "neighbor",
                        android.graphics.drawable.ColorDrawable(blue))
                    cover.drag(direction * cover.width * progress, enabled = true)
                    decor.draw(canvas)
                    val rootLeft = rootLocation[0] - decorLocation[0]
                    val coverLeft = coverLocation[0] - decorLocation[0]
                    val visibleColors = (rootLeft until rootLeft + root.width)
                        .map { frame.getPixel(it, y) }
                        .filter { it == red || it == blue }
                        .toSet()
                    assertEquals("Both current and actual neighbor must be visible on the rotating padded cube",
                        setOf(red, blue), visibleColors)
                    val belowArtwork = coverLocation[1] - decorLocation[1] + cover.height + 12
                    val outsidePixel = frame.getPixel(rootLeft + root.width / 2, belowArtwork)
                    assertEquals(
                        "Artwork must not stretch into controls, direction=$direction, progress=$progress",
                        android.graphics.Color.BLACK,
                        outsidePixel
                    )
                    cover.settle()
                    org.robolectric.shadows.ShadowLooper.idleMainLooper(
                        1, java.util.concurrent.TimeUnit.SECONDS
                    )
                    decor.draw(canvas)
                    assertEquals("Left padding must remain unstretched when settled",
                        android.graphics.Color.BLACK, frame.getPixel(coverLeft - 4, y))
                    assertEquals("Right padding must remain unstretched when settled",
                        android.graphics.Color.BLACK, frame.getPixel(coverLeft + cover.width + 4, y))
                }
                // Near-zero drag start must not stretch the inset square cover out to the screen edges.
                cover.setAdjacentPreview(direction, "neighbor",
                    android.graphics.drawable.ColorDrawable(blue))
                cover.drag(direction * 1f, enabled = true)
                decor.draw(canvas)
                val coverLeft = coverLocation[0] - decorLocation[0]
                assertEquals("Cover must not stretch into left padding when cube rotation starts",
                    android.graphics.Color.BLACK, frame.getPixel(coverLeft - 6, y))
                assertEquals("Cover must not stretch into right padding when cube rotation starts",
                    android.graphics.Color.BLACK, frame.getPixel(coverLeft + cover.width + 6, y))
                cover.settle()
                org.robolectric.shadows.ShadowLooper.idleMainLooper(
                    1, java.util.concurrent.TimeUnit.SECONDS
                )
            }
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun artworkSwipeSelectsTheNeighborWhileAColdResumeIsPaused() {
        runBlocking {
            repo.saveLocalPlaylist("Test list",
                "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n#EXTINF:-1,Beta\nhttps://radio.example/b\n")
        }
        val (alpha, beta) = repo.all()
        prefs.historyIds = listOf(alpha.channelId)
        prefs.activeBrowseParent = StreamingRadioService.ROUTE_CATALOG
        prefs.playMode = QueuePlayMode.SAVED_ORDER
        prefs.artworkTransitionsEnabled = false
        val controller = org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
        org.mockito.Mockito.`when`(controller.isCommandAvailable(androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM))
            .thenReturn(true)
        org.mockito.Mockito.`when`(controller.isCommandAvailable(androidx.media3.common.Player.COMMAND_PREPARE))
            .thenReturn(true)
        assertNull(LivePlaybackHub.snapshot().activeChannelId)
        assertFalse(LivePlaybackHub.snapshot().playbackRequested)
        withActivity(PhoneLibraryActivity::class.java) { activity, root ->
            PhonePlaybackActivity::class.java.getDeclaredField("controller")
                .apply { isAccessible = true }.set(activity, controller)
            measureCompact(root)
            val art = descendants(root).filterIsInstance<PhoneCarouselArtwork>().single()
            val dragDistance = PhoneUi.dp(activity, 80).toFloat()
            fun touch(action: Int, offset: Float) {
                val event = android.view.MotionEvent.obtain(0, 0, action,
                    art.width / 2f + offset, art.height / 2f, 0)
                try { assertTrue(art.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            touch(android.view.MotionEvent.ACTION_DOWN, 0f)
            touch(android.view.MotionEvent.ACTION_MOVE, -dragDistance)
            touch(android.view.MotionEvent.ACTION_UP, -dragDistance)
            val selection = org.mockito.ArgumentCaptor.forClass(androidx.media3.common.MediaItem::class.java)
            org.mockito.Mockito.verify(controller).setMediaItem(selection.capture())
            assertEquals(beta.channelId, RadioStation.parseChannelId(selection.value.mediaId))
            assertEquals(
                StreamingRadioService.ROUTE_CATALOG,
                RadioStation.extractScopeParent(selection.value.mediaId)
            )
            org.mockito.Mockito.verify(controller).prepare()
            org.mockito.Mockito.verify(controller, org.mockito.Mockito.never()).play()
        }
    }

    @Test fun cancelledVerticalArtworkSwipeKeepsFullScreenPlayerOpen() {
        withActivity(PhonePlayerActivity::class.java) { activity, root ->
            measureCompact(root)
            val art = descendants(root).filterIsInstance<PhoneCarouselArtwork>().single()
            val middle = art.width / 2f
            fun touch(action: Int, offset: Float) {
                val event = android.view.MotionEvent.obtain(0, 0, action, middle, middle + offset, 0)
                try { assertTrue(art.dispatchTouchEvent(event)) } finally { event.recycle() }
            }

            touch(android.view.MotionEvent.ACTION_DOWN, 0f)
            touch(android.view.MotionEvent.ACTION_MOVE, PhoneUi.dp(activity, 60).toFloat())
            touch(android.view.MotionEvent.ACTION_CANCEL, PhoneUi.dp(activity, 60).toFloat())
            assertNull(org.robolectric.Shadows.shadowOf(activity).nextStartedActivity)

            touch(android.view.MotionEvent.ACTION_DOWN, 0f)
            touch(android.view.MotionEvent.ACTION_MOVE, PhoneUi.dp(activity, 60).toFloat())
            touch(android.view.MotionEvent.ACTION_UP, PhoneUi.dp(activity, 60).toFloat())
            assertEquals(PhoneLibraryActivity::class.java.name,
                org.robolectric.Shadows.shadowOf(activity).nextStartedActivity.component?.className)
        }
    }

    @Test fun coverDragKeepsTheOriginalDetailsVisibleUntilItSettles() {
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val root = android.widget.FrameLayout(host.get())
            val cover = PhoneCarouselArtwork(host.get())
            val title = TextView(host.get()).apply { text = "Previous station" }
            host.get().setContentView(root)
            root.addView(cover, 160, 160)
            root.addView(title)
            cover.attachDetails(title)
            measureCompact(root)
            cover.drag(80f, enabled = true)
            assertTrue(cover.isMoving)
            cover.displayDetails { title.text = "Latest metadata" }
            assertEquals(View.VISIBLE, title.visibility)
            assertEquals("Previous station", title.text)
            assertEquals(0f, title.rotationY, 0f)
            cover.settle()
            org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(cover.isMoving)
            assertEquals("Latest metadata", title.text)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun fullCoverDragShowsAdjacentFaceBeforeStationCommit() {
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val root = android.widget.FrameLayout(host.get())
            val cover = PhoneCarouselArtwork(host.get())
            host.get().setContentView(root)
            root.addView(cover, 160, 160)
            measureCompact(root)
            val red = android.graphics.Color.RED
            val blue = android.graphics.Color.BLUE
            cover.setImageDrawable(android.graphics.drawable.ColorDrawable(red))
            cover.stationChanged("current", "Current", enabled = true)
            cover.setAdjacentPreview(1, "adjacent", android.graphics.drawable.ColorDrawable(blue))

            val frame = android.graphics.Bitmap.createBitmap(
                root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            val canvas = android.graphics.Canvas(frame)
            host.get().window.decorView.draw(canvas)
            assertEquals(red, frame.getPixel(80, 80))
            cover.drag(160f, enabled = true)
            assertTrue(cover.isMoving)
            host.get().window.decorView.draw(canvas)
            assertEquals(blue, frame.getPixel(8, 80))
            assertEquals(blue, frame.getPixel(152, 80))

            cover.stationChanged("adjacent", "Adjacent", enabled = true)
            cover.setImageDrawable(android.graphics.drawable.ColorDrawable(blue))
            org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(cover.isMoving)
            host.get().window.decorView.draw(canvas)
            assertEquals(blue, frame.getPixel(80, 80))
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land")
    fun landscapeLibraryKeepsStationsLeftOfArtworkAndTransport() {
        withActivity(PhoneLibraryActivity::class.java) { _, root ->
            val density = context.resources.displayMetrics.density
            val width = (800 * density).toInt()
            val height = (360 * density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val views = descendants(root)
            val list = views.filterIsInstance<RecyclerView>().single()
            val cover = views.filterIsInstance<PhoneCarouselArtwork>().single()
            val transport = root.findViewWithTag<View>("phone_primary_transport")
            val actions = root.findViewWithTag<View>("phone_secondary_actions")
            fun bounds(view: View) = Rect().also {
                view.getDrawingRect(it)
                (root as ViewGroup).offsetDescendantRectToMyCoords(view, it)
            }
            assertTrue(bounds(list).right < bounds(cover).left)
            assertTrue(kotlin.math.abs(bounds(cover).centerX() - bounds(transport).centerX()) <= 1)
            assertTrue(bounds(actions).bottom < bounds(cover).top)
            assertTrue(bounds(transport).top >= bounds(cover).bottom)
        }
    }

    @Test fun tappingPlayerTitleCentersTheLibraryWithAPlaylistPlaying() {
        runBlocking {
            repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Night Signal\nhttps://radio.example/a\n")
        }
        val source = repo.playlists().single()
        prefs.activeBrowseParent = "/playlist/${source.id}"
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(repo.sourceStations(source.id).single().channelId))
        withActivity(PhonePlayerActivity::class.java) { activity, root ->
            val title = descendants(root).filterIsInstance<TextView>().single { it.text == "Night Signal" }
            assertTrue(title.performClick())
            val destination = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PhoneLibraryActivity::class.java.name, destination.component?.className)
            assertTrue(destination.getBooleanExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION, false))
            assertEquals("/playlist/${source.id}", AppPreferences(context).activeBrowseParent)
        }
    }

    @Test fun playerLibraryButtonReturnsToLibraryWithAPlaylistPlaying() {
        prefs.activeBrowseParent = "/playlist/saved-source"
        withActivity(PhonePlayerActivity::class.java) { activity, root ->
            descendants(root).single { it.contentDescription == "Restore station library" }.performClick()
            val destination = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PhoneLibraryActivity::class.java.name, destination.component?.className)
            assertFalse(destination.getBooleanExtra(PhonePlayerActivity.CENTER_ACTIVE_STATION, false))
        }
    }

    @Test fun longTrackingMetadataKeepsStationAndFormatAboveDock() {
        runBlocking { repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Night Signal\nhttps://radio.example/a\n") }
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(repo.all().single().channelId))
        LivePlaybackHub.dispatch(PlaybackSignal.TuningStageUpdated(TuningStage.IDLE))
        val title = "Commercial Break - https://ads.example/banner/" + "tracking-field/".repeat(25)
        LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(
            ProgramAnnouncement(
                rawText = title,
                performer = "Artist " + "long name ".repeat(25),
                trackTitle = title
            )
        ))
        LivePlaybackHub.dispatch(PlaybackSignal.AudioSpecsUpdated(
            DecodedAudioSpecs(
                channels = 2,
                sampleRateHz = 48000,
                bitrateKbps = 96,
                formatName = "AAC"
            )
        ))
        withActivity(PhonePlayerActivity::class.java) { _, root ->
            val density = context.resources.displayMetrics.density
            root.measure(View.MeasureSpec.makeMeasureSpec((320 * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((520 * density).toInt(), View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            val dock = root.findViewWithTag<View>("phone_secondary_actions")
            val text = descendants(root).filterIsInstance<TextView>()
            val station = text.single { it.text == "Station: Night Signal" }
            val format = text.single { it.text.contains("48 kHz") }
            assertTrue(absoluteTop(station) + station.height <= absoluteTop(dock))
            assertTrue("Long URL metadata cannot push stream details behind the dock",
                absoluteTop(format) + format.height <= absoluteTop(dock))
        }
    }

    @Test fun dockDk01FavorsPrevNextAndMakesFullSquarePlayAndSecondaryCellsClickable() {
        runBlocking {
            repo.saveLocalPlaylist("Test list",
                "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n#EXTINF:-1,Beta\nhttps://radio.example/b\n")
        }
        val alpha = repo.all().first()
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(alpha.channelId))
        val controller = org.mockito.Mockito.mock(androidx.media3.session.MediaController::class.java)
        val item = androidx.media3.common.MediaItem.Builder().setMediaId(alpha.sessionItemId).build()
        org.mockito.Mockito.`when`(controller.currentMediaItem).thenReturn(item)
        org.mockito.Mockito.`when`(controller.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)).thenReturn(true)
        org.mockito.Mockito.`when`(controller.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)).thenReturn(true)
        withActivity(PhoneLibraryActivity::class.java) { activity, root ->
            PhonePlaybackActivity::class.java.getDeclaredField("controller")
                .apply { isAccessible = true }.set(activity, controller)
            activity.runOnUiThread {
                val refresh = PhonePlaybackActivity::class.java.getDeclaredMethod("refreshPlaybackUi")
                refresh.isAccessible = true
                refresh.invoke(activity)
            }
            measureCompact(root)
            val transport = root.findViewWithTag<ViewGroup>("phone_primary_transport")
            assertEquals(3, transport.childCount)
            val prevSlot = transport.getChildAt(0) as ViewGroup
            val playSlot = transport.getChildAt(1) as ViewGroup
            val nextSlot = transport.getChildAt(2) as ViewGroup
            assertTrue("Prev/Next slots must be wider than the center Play slot",
                prevSlot.width > playSlot.width && nextSlot.width > playSlot.width)
            assertEquals("Prev and Next slots must be symmetric", prevSlot.width, nextSlot.width)
            assertEquals("The 3 slots must cover the full transport width without horizontal gaps",
                transport.width - transport.paddingLeft - transport.paddingRight,
                prevSlot.width + playSlot.width + nextSlot.width)

            assertTrue(prevSlot.performClick())
            org.mockito.Mockito.verify(controller).seekToPreviousMediaItem()
            assertTrue(nextSlot.performClick())
            org.mockito.Mockito.verify(controller).seekToNextMediaItem()
            assertTrue(playSlot.performClick())
            org.mockito.Mockito.verify(controller).play()

            val secondary = root.findViewWithTag<ViewGroup>("phone_secondary_actions")
            val favoriteSlot = secondary.getChildAt(2)
            assertFalse(alpha.channelId in AppPreferences(context).starredIds)
            assertTrue("Clicking the full Favorite column (including caption area) must toggle favorite",
                favoriteSlot.performClick())
            assertTrue(alpha.channelId in AppPreferences(context).starredIds)
        }
    }

    @Test fun shrinkingLibraryViewportKeepsRevealedBottomStationVisibleUntilUserScrolls() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        val entries = (1..12).joinToString("\n", prefix = "#EXTM3U\n") {
            "#EXTINF:-1,Station $it\nhttps://radio.example/$it"
        }
        runBlocking { repo.saveLocalPlaylist("Test list", entries) }
        val all = repo.all()
        val target = all[8]
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(target.channelId))
        val host = Robolectric.buildActivity(PhoneLibraryActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val adapter = PhoneStationAdapter(activity, prefs, repo) {}
            adapter.update(all)
            val list = RecyclerView(activity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
                this.adapter = adapter
            }
            activity.setContentView(list)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
            list.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 360, 320)

            val follow = PhoneStationFollow()
            follow.reveal(list, adapter, "all", target.channelId)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
            list.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 360, 320)

            // Simulate Cast summary bar or 2-line track metadata shrinking the RecyclerView viewport height.
            list.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 360, 220)

            val layout = list.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            val row = layout.findViewByPosition(8)
            assertNotNull("Active station row must remain bound in viewport after height shrink", row)
            assertTrue("Active station row bottom must not be clipped below the shrunk list viewport",
                layout.getDecoratedBottom(row!!) <= list.height - list.paddingBottom)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun externalStationChangeRevealsNewRowEvenAfterPriorUserScroll() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        val entries = (1..20).joinToString("\n", prefix = "#EXTM3U\n") {
            "#EXTINF:-1,Station $it\nhttps://radio.example/$it"
        }
        runBlocking { repo.saveLocalPlaylist("Test list", entries) }
        val all = repo.all()
        val host = Robolectric.buildActivity(PhoneLibraryActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val adapter = PhoneStationAdapter(activity, prefs, repo) {}
            adapter.update(all)
            val list = RecyclerView(activity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
                this.adapter = adapter
            }
            activity.setContentView(list)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY)
            list.measure(widthSpec, heightSpec)
            list.layout(0, 0, 360, 280)

            val follow = PhoneStationFollow()
            follow.reveal(list, adapter, "all", all[0].channelId)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)

            // Simulate user browsing away from station 0.
            list.scrollBy(0, 200)
            // Metadata update for the SAME station must not snap back to row 0.
            follow.reveal(list, adapter, "all", all[0].channelId)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
            val layout = list.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            assertTrue("Same-station update must respect user browse scroll", layout.findFirstVisibleItemPosition() > 0)

            // External station change (Next/Prev/swipe/Cast) to station 15 must reveal row 15.
            follow.reveal(list, adapter, "all", all[15].channelId)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
            list.measure(widthSpec, heightSpec)
            list.layout(0, 0, 360, 280)
            assertNotNull("New station row 15 must be revealed after external station change", layout.findViewByPosition(15))
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun libraryLaunchStaysAtTopWhenLastPlayedStationIsDownTheList() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        val entries = (1..30).joinToString("\n", prefix = "#EXTM3U\n") {
            "#EXTINF:-1,Station $it\nhttps://radio.example/$it"
        }
        runBlocking { repo.saveLocalPlaylist("Test list", entries) }
        val all = repo.all()
        val lastPlayed = all[22]
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(lastPlayed.channelId))
        val host = Robolectric.buildActivity(PhoneLibraryActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            measureCompact(root)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
            measureCompact(root)
            val list = descendants(root).filterIsInstance<RecyclerView>().single()
            val layout = list.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            assertEquals("Cold open must stay at top of station list", 0, layout.findFirstVisibleItemPosition())

            // Subsequent same-station metadata updates must keep the list at the top.
            LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(
                ProgramAnnouncement(rawText = "Artist - Track", performer = "Artist", trackTitle = "Track")
            ))
            org.robolectric.shadows.ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
            measureCompact(root)
            assertEquals("Same-station update after launch must stay at top", 0, layout.findFirstVisibleItemPosition())

            // External station change while open must still reveal the newly selected station.
            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(all[25].channelId))
            org.robolectric.shadows.ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS)
            measureCompact(root)
            assertNotNull("External station change while open must reveal row 25", layout.findViewByPosition(25))
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun initialNonScrollingRevealDoesNotJumpOnSameStationRefreshOrShrink() {
        org.robolectric.Shadows.shadowOf(context).declareComponentUnbindable(
            android.content.ComponentName(context, StreamingRadioService::class.java)
        )
        val entries = (1..25).joinToString("\n", prefix = "#EXTM3U\n") {
            "#EXTINF:-1,Station $it\nhttps://radio.example/$it"
        }
        runBlocking { repo.saveLocalPlaylist("Test list", entries) }
        val all = repo.all()
        val host = Robolectric.buildActivity(PhoneLibraryActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val adapter = PhoneStationAdapter(activity, prefs, repo) {}
            adapter.update(all)
            val list = RecyclerView(activity).apply {
                layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity)
                this.adapter = adapter
            }
            activity.setContentView(list)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
            list.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 360, 300)

            val follow = PhoneStationFollow()
            follow.reveal(list, adapter, "all", all[20].channelId, scrollOnInitialSelection = false)
            follow.reveal(list, adapter, "all", all[20].channelId, scrollOnInitialSelection = false)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
            // Viewport shrink while not actively following must not yank list off the top.
            list.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 360, 220)
            val layout = list.layoutManager as androidx.recyclerview.widget.LinearLayoutManager
            assertEquals("Initial open with scrollOnInitialSelection=false must stay at row 0", 0, layout.findFirstVisibleItemPosition())
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun uiAuditContrastRipplesAndThemeSettingsParityWork() {
        runBlocking {
            repo.saveLocalPlaylist("Test list", "#EXTM3U\n#EXTINF:-1,Harbor FM\nhttps://radio.example/h\n")
        }
        val theme = com.impostorlabs.streamingradio.data.AppearanceTheme.current(context)
        withActivity(PhoneLibraryActivity::class.java) { _, root ->
            val activeTab = descendants(root).filterIsInstance<Button>().single { it.text == "All stations" }
            assertEquals("Active browse tab must use theme.onAccent for WCAG contrast", theme.onAccent, activeTab.currentTextColor)
            val playBtn = descendants(root).filterIsInstance<android.widget.ImageButton>().single { it.contentDescription == "Play" }
            assertEquals("Play/Pause icon must use theme.onAccent for WCAG contrast", theme.onAccent, playBtn.imageTintList?.defaultColor)
            assertTrue("Play/Pause button must expose RippleDrawable feedback", playBtn.background is android.graphics.drawable.RippleDrawable)
        }
        withActivity(PhoneSettingsActivity::class.java) { _, root ->
            val themeRow = root.findViewWithTag<View>("phone_settings_theme_row")
            assertNotNull("Phone Settings must expose Theme parity row", themeRow)
            assertTrue(themeRow.performClick())
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull(dialog)
            val greenChoice = dialog.findViewById<View>(android.R.id.content).findViewWithTag<View>("phone_theme_choice_green")
            assertNotNull(greenChoice)
            assertTrue(greenChoice.performClick())
            assertEquals("green", com.impostorlabs.streamingradio.data.AppearanceTheme.current(context).id)
            com.impostorlabs.streamingradio.data.AppearanceTheme.select(context, com.impostorlabs.streamingradio.data.AppearanceTheme.DEFAULT_ID)
        }
    }

    private fun measureCompact(root: View) {
        val density = context.resources.displayMetrics.density
        root.measure(View.MeasureSpec.makeMeasureSpec((320*density).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((568*density).toInt(), View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun absoluteTop(view: View): Int = view.top + ((view.parent as? View)?.let { absoluteTop(it) - it.scrollY } ?: 0)

    private fun <T : androidx.appcompat.app.AppCompatActivity> withActivity(type: Class<T>, check: (T, View) -> Unit) {
        val host = Robolectric.buildActivity(type)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            host.create()
            check(host.get(), host.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0))
        } finally {
            if (host.get().lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) host.destroy()
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
