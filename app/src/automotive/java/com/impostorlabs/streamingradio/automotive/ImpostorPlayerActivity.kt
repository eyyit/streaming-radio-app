// SPDX-License-Identifier: Apache-2.0
package com.impostorlabs.streamingradio.automotive

import android.content.ComponentName
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.data.StationText
import com.impostorlabs.streamingradio.playback.AudioWaitLabel
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSessionState
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.playback.StationArtworkStore
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Parked controls for the application; driving playback uses the native media host. */
@androidx.annotation.OptIn(UnstableApi::class)
class ImpostorPlayerActivity : AppCompatActivity() {
    private lateinit var stationCatalog: StationCatalog
    private lateinit var preferences: AppPreferences
    private lateinit var artworkResolver: SessionMetadataComposer

    // The smoke instrumentation locates this field by name.
    private lateinit var management: RadioManagement
    private lateinit var managementHost: FrameLayout

    private lateinit var contentBody: LinearLayout
    private lateinit var stationBrowser: LinearLayout
    private lateinit var browseTabs: LinearLayout
    private lateinit var stationList: ListView
    private lateinit var stationAdapter: StationListAdapter

    private lateinit var artworkView: ImageView
    private lateinit var addPlaylistButton: TextView
    private lateinit var titleView: TextView
    private lateinit var artistView: TextView
    private lateinit var stationDetailsView: TextView
    private lateinit var statusView: TextView

    private lateinit var playbackButton: ImageButton
    private lateinit var favoriteButton: ImageButton
    private lateinit var playModeButton: ImageButton
    private lateinit var playModeIndicator: View
    private lateinit var trackArtworkButton: ImageButton
    private lateinit var artworkRefreshTarget: FrameLayout
    private lateinit var artworkLoadingView: ArtworkLoadingView

    private val displayUnits = DisplayUnits()
    private val playbackConnection = PlaybackConnectionOwner()
    private val presentationAdapter = PlayerPresentationAdapter()
    private val statusHandler = Handler(Looper.getMainLooper())

    private val uiPreferences by lazy {
        getSharedPreferences("streaming_radio_ui", MODE_PRIVATE)
    }

    private val statusIndicator by lazy {
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(px(5), px(5))
        }
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            if (!statusUpdatesActive) return
            renderStatus()
            statusHandler.postDelayed(this, 250L)
        }
    }

    private var startedPresentationScope: CoroutineScope? = null
    private var statusUpdatesActive = false
    private var appliedAccent = 0
    private var playerLayout = PlayerLayout.PLAYER_ONLY
    private var browseRoute = StreamingRadioService.ROUTE_CATALOG
    private var visibleStations = emptyList<RadioStation>()
    private var artworkSlideDirection = 0

    private val accentColor: Int
        get() = AppearanceTheme.current(this).accent

    private val trackArtworkHidden: Boolean
        get() = uiPreferences.getBoolean("hide_track_art", false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        stationCatalog = StationCatalog.get(this)
        preferences = AppPreferences(this)
        artworkResolver = SessionMetadataComposer(this, preferences)
        browseRoute = restoredBrowseRoute()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AutomotiveDesign.CANVAS)
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(root)
        androidx.core.view.ViewCompat.requestApplyInsets(root)

        createContentArea(root)
        createManagement()
        createStationBrowser()
        createTransportDock(root)
        applyTheme()
        refreshStationBrowser()
        rebuildPlayerLayout()
        observeApplicationState()
    }

    override fun onStart() {
        super.onStart()
        statusUpdatesActive = true
        statusHandler.removeCallbacks(statusTicker)
        statusHandler.post(statusTicker)
        playbackConnection.open()
    }

    override fun onStop() {
        StationImageDialog.close(this)
        statusUpdatesActive = false
        statusHandler.removeCallbacks(statusTicker)
        setArtworkActivityState(contentBody, active = false)
        setArtworkActivityState(stationBrowser, active = false)
        playbackConnection.close()
        super.onStop()
    }

    override fun onDestroy() {
        if (::management.isInitialized) management.close()
        playbackConnection.close()
        super.onDestroy()
    }

    private fun restoredBrowseRoute(): String =
        when (uiPreferences.getString("browse", StreamingRadioService.ROUTE_CATALOG)) {
            StreamingRadioService.ROUTE_STARRED, "/fav", "/favourites" ->
                StreamingRadioService.ROUTE_STARRED
            else -> StreamingRadioService.ROUTE_CATALOG
        }

    private fun createContentArea(root: LinearLayout) {
        val contentArea = FrameLayout(this)
        root.addView(contentArea, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        contentBody = LinearLayout(this)
        contentArea.addView(
            contentBody,
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                bottomMargin = px(28)
            }
        )

        statusView = textLabel(14f, AutomotiveDesign.STATUS_DIM).apply {
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
            minimumHeight = px(28)
            setPadding(px(12), px(4), px(12), px(4))
            compoundDrawablePadding = px(10)
            fontFeatureSettings = "tnum"
            androidx.core.view.ViewCompat.setAccessibilityLiveRegion(
                this,
                androidx.core.view.ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE
            )
        }
        contentArea.addView(
            statusView,
            FrameLayout.LayoutParams(
                WRAP_CONTENT,
                WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        managementHost = FrameLayout(this)
        contentArea.addView(
            managementHost,
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )
    }

    private fun createManagement() {
        management = RadioManagement(
            this,
            lifecycleScope,
            { station, parent -> playStation(station, parent) },
            {
                applyTheme()
                refreshStationBrowser()
                renderPlayback()
            },
            host = managementHost
        )
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (management.handleBack()) return
                    isEnabled = false
                    try {
                        onBackPressedDispatcher.onBackPressed()
                    } finally {
                        isEnabled = true
                    }
                }
            }
        )
    }

    private fun createStationBrowser() {
        stationBrowser = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(12), px(12), 0)
        }
        browseTabs = LinearLayout(this)
        stationBrowser.addView(
            browseTabs,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )

        val listFrame = FrameLayout(this)
        stationList = ListView(this).apply {
            dividerHeight = 0
            setPadding(0, px(12), 0, px(12))
            clipToPadding = false
            isVerticalScrollBarEnabled = true
        }
        val emptyListNotice = TextView(this).apply {
            tag = "automotive_station_list_empty"
            text = "No favorite stations yet.\nTap the heart on any station to add it."
            textSize = 18f
            setTextColor(AutomotiveDesign.MUTED)
            gravity = Gravity.CENTER
            setPadding(px(24), px(32), px(24), px(32))
            visibility = View.GONE
        }
        stationList.emptyView = emptyListNotice
        stationAdapter = StationListAdapter()
        stationList.adapter = stationAdapter
        stationList.setRecyclerListener { view ->
            (view.tag as? StationRowViews)?.recycle()
        }
        listFrame.addView(stationList, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        listFrame.addView(emptyListNotice, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        stationBrowser.addView(
            listFrame,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        )
    }

    private fun observeApplicationState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                startedPresentationScope = this
                try {
                    setArtworkActivityState(contentBody, active = true)
                    setArtworkActivityState(stationBrowser, active = true)
                    launch {
                        stationCatalog.revisions.collect {
                            refreshStationBrowser()
                            renderPlayback()
                        }
                    }
                    launch {
                        AppPreferences.starredFlow.collect {
                            refreshStationBrowser(force = true)
                            renderPlayback()
                        }
                    }
                    launch {
                        StationArtworkStore.loading.collect {
                            stationAdapter.notifyDataSetChanged()
                            renderPlayback()
                        }
                    }
                    launch {
                        LivePlaybackHub.session.collect {
                            renderPlayback()
                        }
                    }
                    awaitCancellation()
                } finally {
                    startedPresentationScope = null
                    setArtworkActivityState(contentBody, active = false)
                    setArtworkActivityState(stationBrowser, active = false)
                }
            }
        }
    }

    private fun setArtworkActivityState(view: View, active: Boolean) {
        if (view is com.impostorlabs.streamingradio.ui.ArtworkLoadingView) {
            if (active) view.resumeForActivity() else view.stopForActivity()
        } else if (!active && view is ImageView) {
            view.animate().cancel()
            view.clearAnimation()
            view.alpha = 1f
            view.translationX = 0f
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                setArtworkActivityState(view.getChildAt(index), active)
            }
        }
    }

    private fun createTransportDock(root: LinearLayout) {
        val dock = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(4), px(12), px(4))
            background = roundedBackground(AutomotiveDesign.SURFACE, 20)
        }
        root.addView(dock, LinearLayout.LayoutParams(MATCH_PARENT, px(92)))
        dock.addView(
            iconButton(R.drawable.ic_settings_gear, "Settings") {
                management.settings()
            },
            LinearLayout.LayoutParams(px(72), px(72))
        )
        dock.addView(View(this), LinearLayout.LayoutParams(px(72), 1))

        val transportControls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
        }
        dock.addView(
            transportControls,
            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
        )
        transportControls.addView(
            iconButton(R.drawable.ic_transport_previous, "Previous station") {
                artworkSlideDirection = -1
                playbackConnection.controller?.seekToPreviousMediaItem()
            },
            LinearLayout.LayoutParams(px(72), px(72))
        )
        transportControls.addView(View(this), LinearLayout.LayoutParams(px(74), 1))

        playbackButton = iconButton(R.drawable.ic_transport_play, "Play") {
            togglePlayback()
        }.apply {
            background = AutomotiveDesign.rippleSurface(
                this@ImpostorPlayerActivity,
                accentColor,
                radiusDp = 48,
                darkRipple = true
            )
            setPadding(px(10), px(10), px(10), px(10))
        }
        transportControls.addView(
            playbackButton,
            LinearLayout.LayoutParams(px(76), px(76))
        )
        transportControls.addView(View(this), LinearLayout.LayoutParams(px(74), 1))
        transportControls.addView(
            iconButton(R.drawable.ic_transport_next, "Next station") {
                artworkSlideDirection = 1
                playbackConnection.controller?.seekToNextMediaItem()
            },
            LinearLayout.LayoutParams(px(72), px(72))
        )

        createPlayModeControl(dock)
        favoriteButton = iconButton(
            favoriteResource(false),
            "Add station to Favorites"
        ) {
            val station = presentationAdapter.currentStation() ?: return@iconButton
            val selected = preferences.toggleStar(station.channelId)
            bindFavoriteButton(favoriteButton, selected, "station")
            stationCatalog.starred()
        }
        dock.addView(favoriteButton, LinearLayout.LayoutParams(px(72), px(72)))
    }

    private fun createPlayModeControl(dock: LinearLayout) {
        val modeFrame = FrameLayout(this)
        playModeButton = iconButton(
            R.drawable.ic_play_mode_ordered_aa,
            "Play mode: Saved order"
        ) {
            val selectedMode = preferences.cyclePlayMode()
            Toast.makeText(
                this,
                "Play mode: ${selectedMode.label}",
                Toast.LENGTH_SHORT
            ).show()
            renderPlayback()
        }
        modeFrame.addView(
            playModeButton,
            FrameLayout.LayoutParams(MATCH_PARENT, px(72))
        )
        playModeIndicator = View(this).apply {
            background = roundedBackground(accentColor, 4)
        }
        modeFrame.addView(
            playModeIndicator,
            FrameLayout.LayoutParams(
                px(5),
                px(5),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = px(4)
            }
        )
        dock.addView(modeFrame, LinearLayout.LayoutParams(px(72), px(80)))
    }

    private fun togglePlayback() {
        val controller = playbackConnection.controller ?: return
        when {
            controller.playWhenReady -> controller.pause()
            controller.currentMediaItem != null -> controller.play()
            else -> stationCatalog.preferredResumeStation()?.let {
                playStation(it)
            }
        }
    }

    private fun playStation(station: RadioStation, parent: String = browseRoute) {
        val controller = playbackConnection.controller ?: return
        val selection = MediaItem.Builder()
            .setMediaId(RadioStation.scopedMediaId(station.sessionItemId, parent))
            .build()
        controller.setMediaItem(selection)
        controller.prepare()
        controller.play()
    }

    private fun applyTheme() {
        if (!::playbackButton.isInitialized) return
        val theme = AppearanceTheme.current(this)
        if (appliedAccent == theme.accent) return
        appliedAccent = theme.accent
        playbackButton.background = AutomotiveDesign.rippleSurface(
            this,
            theme.accent,
            radiusDp = 48,
            darkRipple = true
        )
        playbackButton.setColorFilter(theme.onAccent)
        playModeIndicator.background = roundedBackground(theme.accent, 4)
        if (::addPlaylistButton.isInitialized) {
            addPlaylistButton.background = AutomotiveDesign.rippleSurface(
                this,
                theme.accent,
                radiusDp = 28,
                darkRipple = true
            )
            addPlaylistButton.setTextColor(theme.onAccent)
        }
    }

    private fun changePlayerLayout() {
        val firstVisible = stationList.firstVisiblePosition
        val topOffset = stationList.getChildAt(0)?.top ?: 0
        playerLayout = when (playerLayout) {
            PlayerLayout.SPLIT -> PlayerLayout.PLAYER_ONLY
            PlayerLayout.PLAYER_ONLY -> PlayerLayout.SPLIT
        }
        rebuildPlayerLayout()
        stationList.post {
            restoreListPosition(firstVisible, topOffset)
        }
    }

    private fun rebuildPlayerLayout() {
        refreshStationBrowser()
        (stationBrowser.parent as? ViewGroup)?.removeView(stationBrowser)
        setArtworkActivityState(contentBody, active = false)
        contentBody.removeAllViews()

        val portrait = displayUnits.isPortrait
        val expanded = playerLayout == PlayerLayout.PLAYER_ONLY
        contentBody.orientation =
            if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        val playerFrame = FrameLayout(this).apply {
            setPadding(px(20), px(16), px(20), px(12))
        }
        val playerSurface = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(20), px(24), px(20))
            background = roundedBackground(AutomotiveDesign.SURFACE, 24)
        }
        playerFrame.addView(
            playerSurface,
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )

        if (portrait) {
            contentBody.addView(
                playerFrame,
                LinearLayout.LayoutParams(
                    MATCH_PARENT,
                    if (expanded) 0 else px(300),
                    if (expanded) 1f else 0f
                )
            )
            if (!expanded) {
                contentBody.addView(
                    stationBrowser,
                    LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
                )
            }
        } else {
            if (!expanded) {
                contentBody.addView(
                    stationBrowser,
                    LinearLayout.LayoutParams(0, MATCH_PARENT, .60f)
                )
            }
            contentBody.addView(
                playerFrame,
                LinearLayout.LayoutParams(
                    0,
                    MATCH_PARENT,
                    if (expanded) 1f else .40f
                )
            )
        }

        createArtworkControls(playerFrame, expanded)
        createPlayerDetails(playerSurface, portrait, expanded)
        renderPlayback()
    }

    private fun createArtworkControls(playerFrame: FrameLayout, expanded: Boolean) {
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        playerFrame.addView(
            controls,
            FrameLayout.LayoutParams(
                px(56),
                WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = px(16)
                marginEnd = px(20)
            }
        )

        controls.addView(
            artworkControl(
                if (expanded) R.drawable.ic_view_restore else R.drawable.ic_view_expand,
                if (expanded) "Restore playlist and player" else "Expand player"
            ) {
                changePlayerLayout()
            },
            LinearLayout.LayoutParams(px(56), px(56))
        )

        trackArtworkButton = artworkControl(
            R.drawable.ic_track_art_hide,
            "Hide track art"
        ) {
            uiPreferences.edit()
                .putBoolean("hide_track_art", !trackArtworkHidden)
                .apply()
            renderPlayback()
        }
        controls.addView(
            trackArtworkButton,
            LinearLayout.LayoutParams(px(56), px(56)).apply {
                topMargin = px(8)
            }
        )

        artworkRefreshTarget = FrameLayout(this).apply {
            background = AutomotiveDesign.iconRipple(this@ImpostorPlayerActivity, 28)
            isClickable = true
            isFocusable = true
            contentDescription = "Try a different artwork image"
            AutomotiveDesign.exposeButtonRole(this)
            setOnClickListener { refreshArtwork() }
        }
        artworkLoadingView = ArtworkLoadingView(this).apply {
            setLoading(false)
            if (startedPresentationScope == null) stopForActivity()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        artworkRefreshTarget.addView(
            artworkLoadingView,
            FrameLayout.LayoutParams(px(28), px(28), Gravity.CENTER)
        )
        controls.addView(
            artworkRefreshTarget,
            LinearLayout.LayoutParams(px(56), px(56)).apply {
                topMargin = px(8)
            }
        )
    }

    private fun createPlayerDetails(
        playerSurface: LinearLayout,
        portrait: Boolean,
        expanded: Boolean
    ) {
        val horizontal = (portrait && !expanded) || (!portrait && expanded)
        val centered = portrait && expanded
        val details = LinearLayout(this).apply {
            orientation =
                if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            // Reserve the utility rail without changing the artwork's approved bounds.
            setPadding(if (centered) px(64) else 0, 0, px(64), 0)
        }
        playerSurface.addView(
            details,
            LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )

        artworkView = artworkImage().apply {
            contentDescription = "Current artwork"
        }
        val artworkFrame = FrameLayout(this)
        artworkFrame.addView(
            artworkView,
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )
        val artworkSize = displayUnits.playerArtworkSize(
            portrait = portrait,
            expanded = expanded,
            horizontal = horizontal
        )
        details.addView(
            artworkFrame,
            LinearLayout.LayoutParams(artworkSize, artworkSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                if (horizontal) marginEnd = px(28) else bottomMargin = px(16)
            }
        )

        val captions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (centered) Gravity.CENTER else Gravity.CENTER_VERTICAL
        }
        details.addView(
            captions,
            if (horizontal) {
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            } else {
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            }
        )

        titleView = textLabel(if (expanded) 36f else 28f).apply {
            maxLines = 2
            setTypeface(null, Typeface.BOLD)
        }
        artistView = textLabel(if (expanded) 27f else 23f)
        stationDetailsView = textLabel(
            if (expanded) 20f else 18f,
            AutomotiveDesign.MUTED
        ).apply {
            fontFeatureSettings = "tnum"
        }
        addPlaylistButton = textButton("Add a playlist", selected = true) {
            management.addPlaylist()
        }.apply {
            textSize = AutomotiveDesign.BUTTON_TEXT_SP
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(AppearanceTheme.current(this@ImpostorPlayerActivity).onAccent)
            contentDescription = "Add a playlist"
        }

        captions.addView(
            addPlaylistButton,
            LinearLayout.LayoutParams(px(240), px(56)).apply {
                gravity = if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
            }
        )
        captions.addView(titleView)
        captions.addView(artistView)
        captions.addView(
            stationDetailsView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = px(8)
            }
        )
        if (centered) {
            listOf(titleView, artistView, stationDetailsView).forEach {
                it.gravity = Gravity.CENTER
            }
        }
    }

    private fun refreshStationBrowser(force: Boolean = false) {
        val stations = when (browseRoute) {
            StreamingRadioService.ROUTE_STARRED -> stationCatalog.starred()
            else -> stationCatalog.all()
        }
        val changed = visibleStations != stations
        visibleStations = stations
        if (changed || force) stationAdapter.notifyDataSetChanged()

        browseTabs.removeAllViews()
        addBrowseTab(
            "All stations (${stationCatalog.all().size})",
            StreamingRadioService.ROUTE_CATALOG,
            1.45f
        )
        addBrowseTab("Favorites", StreamingRadioService.ROUTE_STARRED)
        browseTabs.addView(
            textButton("Playlists") { management.playlists() },
            browseTabLayout(1f, isLast = true)
        )
        (stationList.emptyView as? TextView)?.text = if (browseRoute == StreamingRadioService.ROUTE_STARRED) {
            "No favorite stations yet.\nTap the heart on any station to add it."
        } else {
            "No stations in your library yet."
        }
    }

    private fun addBrowseTab(caption: String, route: String, weight: Float = 1f) {
        browseTabs.addView(
            textButton(caption, selected = browseRoute == route) {
                browseRoute = route
                uiPreferences.edit().putString("browse", route).apply()
                refreshStationBrowser()
                if (visibleStations.isNotEmpty()) stationList.setSelection(0)
            }.apply {
                isSelected = browseRoute == route
            },
            browseTabLayout(weight)
        )
    }

    private fun browseTabLayout(weight: Float, isLast: Boolean = false) =
        LinearLayout.LayoutParams(0, WRAP_CONTENT, weight).apply {
            if (!isLast) marginEnd = px(8)
        }

    private fun restoreListPosition(firstVisible: Int, topOffset: Int) {
        if (visibleStations.isEmpty()) return
        stationList.setSelectionFromTop(
            firstVisible.coerceIn(0, visibleStations.lastIndex),
            topOffset
        )
    }

    private fun moveStation(station: RadioStation, position: Int, distance: Int) {
        if (position + distance !in visibleStations.indices) return
        val firstVisible = stationList.firstVisiblePosition
        val topOffset = stationList.getChildAt(0)?.top ?: 0
        stationCatalog.moveStation(
            station.channelId,
            distance,
            browseRoute == StreamingRadioService.ROUTE_STARRED
        )
        refreshStationBrowser()
        restoreListPosition(firstVisible, topOffset)
    }

    private fun renderPlayback() {
        if (!::artworkView.isInitialized) return
        val presentation = presentationAdapter.player()

        addPlaylistButton.visibility =
            if (presentation.emptyLibrary) View.VISIBLE else View.GONE
        val captionVisibility =
            if (presentation.emptyLibrary) View.GONE else View.VISIBLE
        titleView.visibility = captionVisibility
        artistView.visibility = captionVisibility
        stationDetailsView.visibility = captionVisibility
        titleView.text = presentation.title
        artistView.text = presentation.artist
        stationDetailsView.text = presentation.stationDetails

        playbackButton.setImageResource(
            if (presentation.playbackRequested) {
                R.drawable.ic_transport_pause
            } else {
                R.drawable.ic_transport_play
            }
        )
        playbackButton.contentDescription =
            if (presentation.playbackRequested) "Pause" else "Play"

        playModeButton.setImageResource(
            when (presentation.playMode) {
                QueuePlayMode.SAVED_ORDER -> R.drawable.ic_play_mode_ordered_aa
                QueuePlayMode.MOST_LISTENED -> R.drawable.ic_play_mode_most_listened_aa
                QueuePlayMode.SHUFFLE -> R.drawable.ic_play_mode_shuffle_aa
            }
        )
        val modeSelected = presentation.playMode != QueuePlayMode.SAVED_ORDER
        playModeButton.setColorFilter(if (modeSelected) accentColor else Color.WHITE)
        playModeIndicator.visibility =
            if (modeSelected) View.VISIBLE else View.INVISIBLE
        playModeButton.contentDescription = presentation.playModeDescription
        bindFavoriteButton(favoriteButton, presentation.favorite, "station")

        trackArtworkButton.setImageResource(
            if (presentation.trackArtworkHidden) {
                R.drawable.ic_station_image
            } else {
                R.drawable.ic_track_art_hide
            }
        )
        trackArtworkButton.contentDescription =
            if (presentation.trackArtworkHidden) "Show track art" else "Hide track art"
        trackArtworkButton.isSelected = presentation.trackArtworkHidden

        bindStatus(presentation.status)
        val artworkScope = startedPresentationScope ?: return
        artworkLoadingView.visibility = View.VISIBLE
        artworkLoadingView.setLoading(presentation.artworkBusy)
        artworkLoadingView.alpha =
            if (presentation.onlineArtworkEnabled) 1f else .35f
        artworkRefreshTarget.visibility =
            if (presentation.station != null) View.VISIBLE else View.GONE
        artworkRefreshTarget.isEnabled =
            presentation.station != null &&
                presentation.onlineArtworkEnabled &&
                !presentation.artworkBusy

        val pendingSlide = artworkSlideDirection
        artworkSlideDirection = 0
        BitmapArtworkLoader.into(
            artworkScope,
            presentation.trackArtwork,
            presentation.station?.let(artworkResolver::stationArtworkUri),
            R.drawable.station_artwork_fallback,
            artworkView,
            animate = preferences.artworkTransitionsEnabled,
            slideDirection = pendingSlide
        )
    }

    private fun renderStatus() {
        if (!::statusView.isInitialized) return
        bindStatus(presentationAdapter.status())
    }

    private fun bindStatus(presentation: StatusPresentation) {
        val text = presentation.message.orEmpty()
        if (statusView.text.toString() != text) statusView.text = text
        statusIndicator.setColor(accentColor)
        statusView.setCompoundDrawablesWithIntrinsicBounds(
            if (presentation.showIndicator) statusIndicator else null,
            null,
            null,
            null
        )
        statusView.visibility =
            if (presentation.message == null) View.INVISIBLE else View.VISIBLE
    }

    private fun refreshArtwork() {
        val artworkScope = startedPresentationScope ?: return
        val station = presentationAdapter.currentStation() ?: return
        if (!preferences.onlineArtworkEnabled) return

        val controller = playbackConnection.controller
        val session = LivePlaybackHub.snapshot()
        val trackArtwork = session.artworkUri.takeIf {
            session.activeChannelId == station.channelId
        }
        val refreshTrack =
            !trackArtworkHidden &&
                trackArtwork != null &&
                controller != null &&
                controller.mediaMetadata.artworkUri?.toString() == trackArtwork

        if (refreshTrack && controller != null) {
            controller.sendCustomCommand(
                StreamingRadioService.CMD_REFRESH_ARTWORK,
                Bundle().apply { putString("channelId", station.channelId) }
            )
            return
        }

        artworkScope.launch {
            val result = StationArtworkStore.tryNext(
                this@ImpostorPlayerActivity,
                station
            )
            Toast.makeText(
                this@ImpostorPlayerActivity,
                result,
                Toast.LENGTH_SHORT
            ).show()
            stationAdapter.notifyDataSetChanged()
            renderPlayback()
        }
    }

    private fun openStationImage(station: RadioStation) {
        val artworkScope = startedPresentationScope ?: return
        StationImageDialog.show(
            this,
            station,
            artworkScope,
            changed = {
                stationAdapter.notifyDataSetChanged()
                renderPlayback()
            },
            onOpenSettings = { management.settings() },
            host = managementHost
        )
    }

    private fun favoriteResource(selected: Boolean): Int =
        if (selected) R.drawable.ic_star_filled_aa else R.drawable.ic_star_outline_aa

    private fun bindFavoriteButton(
        button: ImageButton,
        selected: Boolean,
        stationLabel: String
    ) {
        button.setImageResource(favoriteResource(selected))
        button.setColorFilter(if (selected) accentColor else Color.WHITE)
        button.contentDescription = if (selected) {
            "Remove $stationLabel from Favorites"
        } else {
            "Add $stationLabel to Favorites"
        }
    }

    private fun px(value: Int): Int = displayUnits.pixels(value)

    private fun roundedBackground(color: Int, radius: Int = 24) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = px(radius).toFloat()
        }

    private fun rippleBackground(
        color: Int,
        radius: Int,
        rippleColor: Int = AutomotiveDesign.RIPPLE_LIGHT
    ) = if (color == Color.TRANSPARENT) {
        AutomotiveDesign.iconRipple(this, radius)
    } else {
        AutomotiveDesign.rippleSurface(
            this,
            color,
            radiusDp = radius,
            darkRipple = rippleColor == AutomotiveDesign.RIPPLE_DARK
        )
    }

    private fun textLabel(size: Float, color: Int = AutomotiveDesign.TEXT) =
        TextView(this).apply {
            textSize = size
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

    private fun textButton(
        caption: String,
        selected: Boolean = false,
        action: () -> Unit
    ) = textLabel(
        16f,
        if (selected) AppearanceTheme.current(this).onAccent else AutomotiveDesign.TEXT
    ).apply {
        text = caption
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        setPadding(px(12), px(8), px(12), px(8))
        background = AutomotiveDesign.rippleSurface(
            this@ImpostorPlayerActivity,
            if (selected) accentColor else AutomotiveDesign.CONTROL,
            radiusDp = 28,
            darkRipple = selected
        )
        minHeight = px(52)
        minimumHeight = px(52)
        isClickable = true
        isFocusable = true
        AutomotiveDesign.exposeButtonRole(this)
        setOnClickListener { action() }
    }

    private fun iconButton(
        resource: Int,
        description: String,
        action: () -> Unit
    ) = ImageButton(this).apply {
        setImageResource(resource)
        contentDescription = description
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(px(18), px(18), px(18), px(18))
        setColorFilter(AutomotiveDesign.TEXT)
        background = AutomotiveDesign.iconRipple(this@ImpostorPlayerActivity, 36)
        setOnClickListener { action() }
    }

    private fun artworkControl(
        resource: Int,
        description: String,
        action: () -> Unit
    ) = iconButton(resource, description, action).apply {
        setPadding(px(14), px(14), px(14), px(14))
    }

    private fun artworkImage() = ImageView(this).apply {
        setImageResource(R.drawable.station_artwork_fallback)
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBackground(AutomotiveDesign.FIELD, 12)
        clipToOutline = true
    }

    private enum class PlayerLayout {
        SPLIT,
        PLAYER_ONLY
    }

    /** Converts approved dp dimensions using the current configuration. */
    private inner class DisplayUnits {
        private val metrics
            get() = resources.displayMetrics

        val isPortrait: Boolean
            get() = metrics.heightPixels > metrics.widthPixels

        fun pixels(value: Int): Int = (value * metrics.density).toInt()

        fun playerArtworkSize(
            portrait: Boolean,
            expanded: Boolean,
            horizontal: Boolean
        ): Int {
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val minimum = pixels(80)
            val preferred = when {
                portrait && !expanded -> pixels(224).coerceAtMost(width / 3)
                portrait -> pixels(400)
                    .coerceAtMost(width - pixels(120))
                    .coerceAtMost((height * .47f).toInt())
                expanded -> (width * .43f).toInt()
                    .coerceAtMost(height - pixels(180))
                else -> (width * .30f).toInt().coerceAtMost(pixels(230))
            }.coerceAtLeast(minimum)

            if (horizontal) return preferred
            val playerWidth =
                if (portrait || expanded) width else (width * .40f).toInt()
            val horizontalInsets = pixels(if (portrait && expanded) 216 else 152)
            return preferred.coerceAtMost(
                (playerWidth - horizontalInsets).coerceAtLeast(minimum)
            )
        }
    }

    /**
     * A connection attempt owns its future until close, even after it succeeds.
     * Media3 therefore handles release for both pending and connected attempts.
     */
    private inner class PlaybackConnectionOwner {
        var controller: MediaController? = null
            private set

        private var connectionFuture: ListenableFuture<MediaController>? = null
        private var attachedListener: Player.Listener? = null
        private var connectionRevision = 0L

        fun open() {
            close()
            val revision = connectionRevision
            val pending = MediaController.Builder(
                this@ImpostorPlayerActivity,
                SessionToken(
                    this@ImpostorPlayerActivity,
                    ComponentName(
                        this@ImpostorPlayerActivity,
                        StreamingRadioService::class.java
                    )
                )
            ).buildAsync()
            connectionFuture = pending

            pending.addListener(
                {
                    if (revision == connectionRevision && connectionFuture === pending) {
                        attachCompletedConnection(pending, revision)
                    }
                },
                ContextCompat.getMainExecutor(this@ImpostorPlayerActivity)
            )
        }

        private fun attachCompletedConnection(
            pending: ListenableFuture<MediaController>,
            revision: Long
        ) {
            val connected = try {
                pending.get()
            } catch (_: CancellationException) {
                return
            } catch (_: ExecutionException) {
                return
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }

            controller = connected
            val listener = object : Player.Listener {
                private fun update(refreshStations: Boolean = false) {
                    if (revision != connectionRevision || controller !== connected) return
                    renderPlayback()
                    if (refreshStations) stationAdapter.notifyDataSetChanged()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    update(refreshStations = true)
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    update(refreshStations = true)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    update()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    update()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    update()
                }

                override fun onPlaybackSuppressionReasonChanged(
                    playbackSuppressionReason: Int
                ) {
                    update()
                }
            }
            attachedListener = listener
            connected.addListener(listener)
            renderPlayback()
            stationAdapter.notifyDataSetChanged()
        }

        fun close() {
            connectionRevision++
            val connected = controller
            val listener = attachedListener
            val pending = connectionFuture
            controller = null
            attachedListener = null
            connectionFuture = null

            if (connected != null && listener != null) {
                connected.removeListener(listener)
            }
            if (pending != null) MediaController.releaseFuture(pending)
        }
    }

    private data class StatusPresentation(
        val message: String?,
        val showIndicator: Boolean
    )

    private data class PlayerPresentation(
        val station: RadioStation?,
        val emptyLibrary: Boolean,
        val title: String,
        val artist: String,
        val stationDetails: String,
        val playbackRequested: Boolean,
        val favorite: Boolean,
        val playMode: QueuePlayMode,
        val playModeDescription: String,
        val trackArtworkHidden: Boolean,
        val trackArtwork: Uri?,
        val onlineArtworkEnabled: Boolean,
        val artworkBusy: Boolean,
        val status: StatusPresentation
    )

    private data class StationPresentation(
        val selected: Boolean,
        val subtitle: String,
        val favorite: Boolean,
        val artworkBusy: Boolean
    )

    /** Maps service, catalog, and preference state into values consumed by the views. */
    private inner class PlayerPresentationAdapter {
        private val audioWaitLabel = AudioWaitLabel()

        fun currentStation(
            controller: MediaController? = playbackConnection.controller
        ): RadioStation? {
            val channelId = controller?.currentMediaItem?.mediaId
                ?.let(RadioStation::parseChannelId)
            return channelId?.let(stationCatalog::findById)
                ?: stationCatalog.preferredResumeStation()
        }

        fun player(): PlayerPresentation {
            val controller = playbackConnection.controller
            val station = currentStation(controller)
            val session = LivePlaybackHub.snapshot()
            val metadata = controller?.mediaMetadata
            val trackTitle = metadata?.title?.toString().orEmpty()
                .takeUnless { it == station?.title }.orEmpty()
            val hidden = trackArtworkHidden
            val onlineArtwork = preferences.onlineArtworkEnabled
            val trackBusy = trackArtworkBusy(station, session, hidden, onlineArtwork)
            val playMode = preferences.playMode
            val nextMode = playMode.next(preferences.mostListenedModeEnabled)
            val quality = session.audioSpecs
                ?.takeIf { session.activeChannelId == station?.channelId }
                ?.summaryLine()
                ?.takeIf { it.isNotBlank() }

            return PlayerPresentation(
                station = station,
                emptyLibrary = station == null &&
                    stationCatalog.all().isEmpty() &&
                    stationCatalog.starred().isEmpty(),
                title = trackTitle.ifBlank { station?.title.orEmpty() },
                artist = if (trackTitle.isNotBlank()) {
                    metadata?.artist?.toString().orEmpty()
                } else {
                    ""
                },
                stationDetails = listOfNotNull(station?.title, quality)
                    .joinToString("  ·  "),
                playbackRequested = controller?.playWhenReady == true,
                favorite = station?.channelId in preferences.starredIds,
                playMode = playMode,
                playModeDescription =
                    "Play mode: ${playMode.label}. Change to ${nextMode.label}.",
                trackArtworkHidden = hidden,
                trackArtwork = metadata?.artworkUri?.takeUnless { hidden },
                onlineArtworkEnabled = onlineArtwork,
                artworkBusy = trackBusy || stationArtworkBusy(station),
                status = status(controller, station, session, trackBusy)
            )
        }

        fun status(): StatusPresentation {
            val controller = playbackConnection.controller
            val station = currentStation(controller)
            val session = LivePlaybackHub.snapshot()
            return status(
                controller,
                station,
                session,
                trackArtworkBusy(
                    station,
                    session,
                    trackArtworkHidden,
                    preferences.onlineArtworkEnabled
                )
            )
        }

        private fun status(
            controller: MediaController?,
            station: RadioStation?,
            session: PlaybackSessionState,
            trackBusy: Boolean
        ): StatusPresentation {
            val now = SystemClock.elapsedRealtime()
            val audioMessage = audioWaitLabel.text(
                stationId = station?.channelId,
                wantsToPlay = controller?.playWhenReady == true,
                playing = controller?.isPlaying == true,
                suppressed = controller != null &&
                    controller.playbackSuppressionReason !=
                    Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                status = session.effectivePhase,
                nowMs = now,
                offline = session.offline,
                permanentFailure = session.permanentFailure
            )
            val message = when {
                audioMessage != null -> audioMessage
                trackBusy -> "Loading album art…"
                controller?.isPlaying == true -> session.missingTrackNotice(now)
                else -> null
            }
            val showIndicator = when {
                audioMessage != null -> audioMessage != "Station unavailable"
                else -> trackBusy
            }
            return StatusPresentation(message, showIndicator)
        }

        private fun trackArtworkBusy(
            station: RadioStation?,
            session: PlaybackSessionState,
            hidden: Boolean,
            onlineArtwork: Boolean
        ): Boolean =
            !hidden &&
                onlineArtwork &&
                session.artworkBusy &&
                station != null &&
                station.channelId == session.activeChannelId

        private fun stationArtworkBusy(station: RadioStation?): Boolean =
            station != null &&
                preferences.onlineArtworkEnabled &&
                station.channelId in StationArtworkStore.loading.value

        fun station(station: RadioStation): StationPresentation {
            val controller = playbackConnection.controller
            val selected = controller?.currentMediaItem?.mediaId
                ?.let(RadioStation::parseChannelId) == station.channelId
            val subtitle = when {
                stationCatalog.isDetachedStarred(station.channelId) ->
                    "Not in current playlists"
                selected -> listOfNotNull(
                    controller?.mediaMetadata?.artist,
                    controller?.mediaMetadata?.title?.takeUnless {
                        it.toString() == station.title
                    }
                ).joinToString(" · ").ifBlank { StationText.subtitle(station) }
                else -> StationText.subtitle(station)
            }
            return StationPresentation(
                selected = selected,
                subtitle = subtitle,
                favorite = station.channelId in preferences.starredIds,
                artworkBusy = stationArtworkBusy(station)
            )
        }
    }

    private inner class StationListAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleStations.size

        override fun getItem(position: Int): RadioStation? =
            visibleStations.getOrNull(position)

        override fun getItemId(position: Int): Long =
            getItem(position)?.channelId?.hashCode()?.toLong()
                ?: AdapterView.INVALID_ROW_ID

        override fun hasStableIds(): Boolean = true

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup
        ): View {
            val station = getItem(position)
                ?: return View(this@ImpostorPlayerActivity).apply {
                    layoutParams = AbsListView.LayoutParams(MATCH_PARENT, 0)
                }
            val views = convertView?.tag as? StationRowViews ?: StationRowViews()
            views.bind(station, position, presentationAdapter.station(station))
            return views.root
        }
    }

    private inner class StationRowViews {
        private var stationSelected = false

        val root = object : LinearLayout(this@ImpostorPlayerActivity) {
            override fun setSelected(selected: Boolean) {
                // ListView cursor selection must not replace the current-station state.
                super.setSelected(stationSelected)
            }
        }.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(10), px(8), px(6), px(8))
            layoutParams = AbsListView.LayoutParams(MATCH_PARENT, px(103))
        }

        private val stationImage = artworkImage().apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val imageLoading = ArtworkLoadingView(this@ImpostorPlayerActivity).apply {
            if (startedPresentationScope == null) stopForActivity()
            contentDescription = "Loading station artwork"
            visibility = View.GONE
        }
        private val stationName = textLabel(22f).apply {
            setTypeface(null, Typeface.BOLD)
        }
        private val stationSubtitle = textLabel(16f, AutomotiveDesign.MUTED)
        private val moveUpButton = rowAction(R.drawable.ic_move_up)
        private val moveDownButton = rowAction(R.drawable.ic_move_down)
        private val rowFavoriteButton = rowAction(favoriteResource(false))
        private val stationImageButton = rowAction(R.drawable.ic_station_image)

        init {
            root.tag = this
            val imageFrame = FrameLayout(this@ImpostorPlayerActivity)
            imageFrame.addView(
                stationImage,
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
            imageFrame.addView(
                imageLoading,
                FrameLayout.LayoutParams(
                    px(20),
                    px(20),
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    setMargins(0, 0, px(5), px(5))
                }
            )
            root.addView(
                imageFrame,
                LinearLayout.LayoutParams(px(64), px(64)).apply {
                    marginEnd = px(10)
                }
            )

            val captions = LinearLayout(this@ImpostorPlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(stationName)
                addView(stationSubtitle)
            }
            root.addView(
                captions,
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            )
            listOf(
                moveUpButton,
                moveDownButton,
                rowFavoriteButton,
                stationImageButton
            ).forEach {
                root.addView(it, LinearLayout.LayoutParams(px(48), px(64)))
            }
        }

        fun bind(
            station: RadioStation,
            position: Int,
            presentation: StationPresentation
        ) {
            stationSelected = presentation.selected
            root.isSelected = stationSelected
            root.isClickable = true
            root.isFocusable = true
            root.background = AutomotiveDesign.rippleSurface(
                this@ImpostorPlayerActivity,
                if (presentation.selected) AutomotiveDesign.CONTROL else Color.TRANSPARENT,
                radiusDp = 16
            )
            root.setOnClickListener { playStation(station) }
            stationName.text = station.title
            stationSubtitle.text = presentation.subtitle

            bindMoveButton(moveUpButton, station, position, -1)
            bindMoveButton(moveDownButton, station, position, 1)

            rowFavoriteButton.visibility = View.VISIBLE
            bindFavoriteButton(rowFavoriteButton, presentation.favorite, station.title)
            rowFavoriteButton.setOnClickListener {
                val selected = preferences.toggleStar(station.channelId)
                bindFavoriteButton(rowFavoriteButton, selected, station.title)
                stationCatalog.starred()
            }

            stationImageButton.contentDescription = "Change ${station.title} station image"
            stationImageButton.setOnClickListener { openStationImage(station) }
            val artworkScope = startedPresentationScope
            if (artworkScope == null) imageLoading.stopForActivity()
            else imageLoading.resumeForActivity()
            imageLoading.visibility =
                if (presentation.artworkBusy) View.VISIBLE else View.GONE

            if (artworkScope == null) return
            BitmapArtworkLoader.into(
                artworkScope,
                null,
                artworkResolver.stationArtworkUri(station),
                R.drawable.station_artwork_fallback,
                stationImage
            )
        }

        fun recycle() {
            stationSelected = false
            root.isSelected = false
            imageLoading.stopForActivity()
        }

        private fun bindMoveButton(
            button: ImageButton,
            station: RadioStation,
            position: Int,
            distance: Int
        ) {
            button.contentDescription =
                "Move ${station.title} ${if (distance < 0) "up" else "down"}"
            button.isEnabled = position + distance in visibleStations.indices
            button.alpha = if (button.isEnabled) 1f else .38f
            button.setOnClickListener {
                moveStation(station, position, distance)
            }
        }

        private fun rowAction(resource: Int) = iconButton(resource, "") {}.apply {
            setPadding(px(11), px(11), px(11), px(11))
        }
    }
}
