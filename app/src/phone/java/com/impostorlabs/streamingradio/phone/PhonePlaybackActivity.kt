package com.impostorlabs.streamingradio.phone

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.R.drawable.ic_star_filled as favoriteSelectedIcon
import com.impostorlabs.streamingradio.R.drawable.ic_star_outline as favoriteUnselectedIcon
import com.impostorlabs.streamingradio.R.drawable.station_artwork_fallback as playbackArtworkPlaceholder
import com.impostorlabs.streamingradio.data.*
import com.impostorlabs.streamingradio.playback.*
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader.ArtworkRequest
import kotlin.math.abs

internal fun phonePlaybackStatusLabel(
    status: ConnectionPhase,
    hasCurrentStreamFormat: Boolean,
    offline: Boolean = false
): String? = when (status) {
    ConnectionPhase.CONNECTING ->
        if (hasCurrentStreamFormat) "Buffering…" else "Connecting…"
    ConnectionPhase.RECOVERING -> if (offline) "Waiting for network" else "Reconnecting…"
    ConnectionPhase.ERROR -> "Station unavailable"
    ConnectionPhase.IDLE, ConnectionPhase.LIVE -> null
}

/** Coordinates the phone session, shared transport controls and artwork destinations. */
@androidx.annotation.OptIn(UnstableApi::class)
abstract class PhonePlaybackActivity : AppCompatActivity() {
    protected lateinit var prefs: AppPreferences
    protected lateinit var repo: StationCatalog
    protected lateinit var metadata: SessionMetadataComposer
    protected var controller: MediaController? = null
        private set
    protected open val showMiniPlayer = true
    protected open val hideDockWhenKeyboardOpen = false
    protected var splitTransportHost: LinearLayout? = null
    protected abstract fun buildBody(): View
    protected open fun renderContent() {}
    private var pendingController: ListenableFuture<MediaController>? = null
    private var contentReady = false
    private var sessionConnectionFailed = false
    private lateinit var castController: PhoneCastController
    private lateinit var status: TextView
    private lateinit var previous: ImageButton
    private lateinit var play: ImageButton
    private lateinit var next: ImageButton
    private lateinit var favorite: ImageButton
    private lateinit var shuffle: ImageButton
    private var shuffleLabel: TextView? = null
    private data class RememberedCover(
        val rawText: String,
        val uri: Uri
    )

    private val artworkDestinations = mutableListOf<PhoneCarouselArtwork>()
    private val rememberedTrackArtwork = LruCache<String, RememberedCover>(6)
    private var swipePreviewStep = 0
    private var displayedPreviewStep = 0
    private var previewChannelId: String? = null
    private var previewJob: Job? = null
    private var miniArt: PhoneCarouselArtwork? = null
    private var miniTitle: TextView? = null
    private var miniArtist: TextView? = null
    private var miniStation: TextView? = null
    private var mini: View? = null
    private var artVisibility: ImageButton? = null
    private var artRefresh: ImageButton? = null
    private var artLoading: PhoneGradientLoadingView? = null
    private var stationArea: View? = null
    private var browseControls: View? = null
    protected var playerTransitionViews: List<View> = emptyList()
    protected var settingsActionView: View? = null
    protected var castButtonView: View? = null
    protected var headerRestoreView: View? = null
    protected var headerTitleBrandView: TextView? = null
    protected var artRefreshBoxView: View? = null
    private val displayPreferences by lazy { getSharedPreferences("phone_player", MODE_PRIVATE) }
    protected val artworkHidden get() = displayPreferences.getBoolean("hide_art", false)
    private var frameRefreshQueued = false
    private val frameRefresh = Runnable {
        frameRefreshQueued = false
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) refreshPlaybackUi()
    }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) refreshPlaybackUi()
    }
    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            castController.onLocalPlaybackChanged()
            if (swipePreviewStep != 0 && events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED
                )) updateCarouselPreview(swipePreviewStep)
            schedulePlaybackRefresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.requestFeature(Window.FEATURE_ACTIVITY_TRANSITIONS)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = AppPreferences(this); repo = StationCatalog.get(this); metadata = SessionMetadataComposer(this, prefs)
        castController = PhoneCastRouting.get(applicationContext).controller
        val root = PhoneUi.column(this).apply {
            setBackgroundColor(PhoneUi.CANVAS)
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        root.addView(buildBody(), LinearLayout.LayoutParams(-1, 0, 1f))
        if (showMiniPlayer) root.addView(buildMiniPlayer())
        if (this !is PhonePlayerActivity) root.addView(PhoneCastUi.dockRow(this))
        val dock = buildDock()
        (splitTransportHost ?: root).addView(dock)
        status = PhoneUi.text(this, size = 14f, muted = true).apply {
            tag = "phone_playback_status"
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 12)
            visibility = View.INVISIBLE
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        val screen = object : FrameLayout(this) {
            private val dockBounds = android.graphics.Rect()
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                dock.getDrawingRect(dockBounds)
                offsetDescendantRectToMyCoords(dock, dockBounds)
                val statusBottom = dockBounds.top - dp(4)
                status.offsetTopAndBottom(statusBottom - status.bottom)
                if (splitTransportHost != null) {
                    val center = dockBounds.centerX()
                    status.offsetLeftAndRight(center - (status.left + status.width / 2))
                }
            }
        }
        screen.addView(root, FrameLayout.LayoutParams(-1, -1))
        screen.addView(status, FrameLayout.LayoutParams(-2, playbackStatusHeight(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { marginStart = dp(16); marginEnd = dp(16) })
        setContentView(screen)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (hideDockWhenKeyboardOpen) {
                val imeVisible = ime.bottom > bars.bottom
                dock.visibility = if (imeVisible) View.GONE else View.VISIBLE
            }
            v.setPadding(dp(16) + bars.left, bars.top, dp(16) + bars.right, dp(8) + maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
        contentReady = true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    var previousSession: PlaybackSessionState? = null
                    LivePlaybackHub.session.collect { session ->
                        val previous = previousSession
                        previousSession = session
                        if (previous == null || previous.activeChannelId != session.activeChannelId ||
                            previous.audioSpecs != session.audioSpecs
                        ) castController.onLocalPlaybackChanged()
                        schedulePlaybackRefresh()
                    }
                }
                listOf(
                    AppPreferences.starredFlow,
                    repo.revisions,
                    StationArtworkStore.loading,
                    StationArtworkStore.revisions
                ).forEach { flow ->
                    launch { flow.collect { schedulePlaybackRefresh() } }
                }
                // Elapsed playback time updates the notice without triggering artwork work.
                launch { while (isActive) { delay(1_000); renderStatus() } }
            }
        }
        refreshPlaybackUi()
    }

    override fun onStart() {
        super.onStart()
        if (PhoneCastGmsHealth.maybeRestartIdleOnForeground(this)) return
        artLoading?.resumeForActivity(); prefs.observeChanges(preferenceListener)
        PhoneCastRouting.get(applicationContext).listeners.add(::refreshPlaybackUi)
        sessionConnectionFailed = false
        val pending = MediaController.Builder(this,
            SessionToken(this, ComponentName(this, StreamingRadioService::class.java))).buildAsync()
        pendingController = pending
        pending.addListener({
            if (pendingController !== pending) return@addListener
            try { controller = pending.get().also { it.addListener(playerListener) }; castController.onLocalPlaybackChanged() }
            catch (_: Exception) { sessionConnectionFailed = true }
            refreshPlaybackUi()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        window.decorView.removeCallbacks(frameRefresh)
        frameRefreshQueued = false
        finishArtworkPreview()
        PhoneCastRouting.get(applicationContext).listeners.remove(::refreshPlaybackUi)
        prefs.stopObservingChanges(preferenceListener)
        controller?.removeListener(playerListener); controller = null
        artLoading?.stopForActivity()
        val pending = pendingController; pendingController = null
        if (pending != null) MediaController.releaseFuture(pending)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        renderContent()
        stationArea?.let {
            PhoneWheelTransition.playIncoming(this, it, playerTransitionViews, browseControls,
                ::onStationAreaMotion, ::stationAreaReady)
        }
    }

    protected open fun onStationAreaMotion(moving: Boolean) {
        mini?.let { row ->
            row.animate().cancel()
            if (moving) row.alpha = 0f
            else if (android.animation.ValueAnimator.areAnimatorsEnabled()) row.animate().alpha(1f).setDuration(100).start()
            else row.alpha = 1f
        }
    }

    protected open fun stationAreaReady(): Boolean = true

    private fun schedulePlaybackRefresh() {
        if (frameRefreshQueued) return
        frameRefreshQueued = true
        window.decorView.postOnAnimation(frameRefresh)
    }

    protected fun dp(value: Int) = PhoneUi.dp(this, value)

    protected fun playbackStatusHeight(): Int {
        if (!::status.isInitialized) return dp(24)
        val metrics = status.paint.fontMetricsInt
        return maxOf(dp(24), metrics.bottom - metrics.top)
    }

    protected fun shownStation(): RadioStation? =
        ownedCastDisplayStation() ?: localHubDisplayStation() ?: repo.preferredResumeStation()

    private fun ownedCastDisplayStation(): RadioStation? {
        val routing = PhoneCastRouting.get(applicationContext)
        if (!routing.controller.isCasting()) return null
        // An explicit receiver selection supersedes both the previous Cast item and local state.
        return routing.controller.pendingTargetStationId()?.let(repo::findById)
            ?: routing.displaySnapshot()?.stationId?.let(repo::findById)
    }

    private fun localHubDisplayStation(): RadioStation? =
        LivePlaybackHub.snapshot().activeChannelId?.let(repo::findById)

    private fun activePlaybackStation(): RadioStation? = controller?.currentMediaItem?.mediaId?.let(repo::findByMediaId)

    internal fun activeCastMetadata(stationId: String? = shownStation()?.channelId): PhoneCastMetadataPoller.CastPolledMetadata? =
        PhoneCastRouting.get(applicationContext).activeCastMetadata(stationId)

    protected fun trackText(stationId: String? = shownStation()?.channelId): TrackDisplayLines {
        val session = LivePlaybackHub.snapshot()
        val castMeta = activeCastMetadata(stationId)
        if (castMeta?.announcementExplicitlyCleared == true) {
            return SessionMetadataComposer.formatTrackLines(null, null, prefs.showReleaseYear)
        }
        val busMatchesStation = stationId != null && stationId == session.activeChannelId
        val polledTrack = castMeta?.announcement
        val busTrack = if (busMatchesStation) session.announcement.takeUnless { session.isTuning } else null
        val busMatchesPolledTrack = busMatchesStation &&
            (polledTrack == null || (busTrack != null && busTrack.rawText == polledTrack.rawText))
        val now = polledTrack ?: busTrack
        val info = if (polledTrack != null) {
            castMeta?.recordingMeta ?: if (busMatchesPolledTrack) session.recordingMeta else null
        } else if (busMatchesStation) {
            session.recordingMeta
        } else null
        return SessionMetadataComposer.formatTrackLines(now, info, prefs.showReleaseYear)
    }

    protected fun collectionLabel(parent: String = prefs.activeBrowseParent): String = when (parent) {
        StreamingRadioService.ROUTE_STARRED -> "Favorites"
        StreamingRadioService.ROUTE_CATALOG, "" -> "All stations"
        else -> repo.playlists().firstOrNull { "/playlist/${it.id}" == parent }?.name ?: "Collection unavailable"
    }

    protected fun collectionMembers(parent: String): List<RadioStation> = when (parent) {
        StreamingRadioService.ROUTE_STARRED -> repo.starred()
        StreamingRadioService.ROUTE_CATALOG, "" -> repo.all()
        else -> if (parent.startsWith("/playlist/")) repo.sourceStations(parent.removePrefix("/playlist/")) else emptyList()
    }

    protected fun playStation(
        station: RadioStation,
        browseParent: String,
        explicitCollectionSelection: Boolean = false
    ) {
        val c = controller ?: return message("Playback is connecting. Try again.")
        val castWillHandle = castController.isCasting() || castController.hasOwnableCastSession()
        castController.onExplicitStationSelection(station.channelId, wantPlay = castWillHandle)
        val scopedId = RadioStation.scopedMediaId(station.sessionItemId, browseParent)
        val mediaId = if (explicitCollectionSelection) {
            StreamingRadioService.PHONE_SELECTION_PREFIX + scopedId
        } else scopedId
        if (castWillHandle) c.playWhenReady = false
        c.setMediaItem(MediaItem.Builder().setMediaId(mediaId).build())
        c.prepare()
        if (!castWillHandle) c.play()
    }

    protected fun chooseCollection(parent: String): Boolean {
        if (collectionMembers(parent).isEmpty()) { message("${collectionLabel(parent)} has no stations. Current audio kept."); return false }
        val c = controller ?: run { message("Playback is connecting. Try again."); return false }
        castController.onExplicitQueueNavigation()
        val wasPlaying = c.playWhenReady
        c.setMediaItem(MediaItem.Builder().setMediaId(parent).build())
        c.prepare(); c.playWhenReady = wasPlaying
        return true
    }

    protected fun message(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()

    protected fun attachTrackLongPressCopy(
        vararg views: TextView,
        titleProvider: () -> CharSequence?,
        artistProvider: () -> CharSequence?
    ) {
        val listener = View.OnLongClickListener { view ->
            val copied = copyTrackMetadataToClipboard(titleProvider(), artistProvider())
            if (copied) {
                view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
            copied
        }
        views.forEach { view ->
            view.isLongClickable = true
            view.setOnLongClickListener(listener)
        }
    }

    internal fun formatTrackSearchQuery(
        rawTitle: CharSequence?,
        rawArtist: CharSequence?,
        stationTitle: CharSequence? = null
    ): String? {
        val title = rawTitle?.toString()?.trim().orEmpty()
        val artist = rawArtist?.toString()?.trim().orEmpty()
        val station = stationTitle?.toString()?.trim().orEmpty()
        if (title.isBlank() && artist.isBlank()) return null
        if (artist.isBlank() && (
                title == "Add a playlist to start" ||
                title == "Casting" ||
                (station.isNotBlank() && title.equals(station, ignoreCase = true))
            )
        ) {
            return null
        }
        return when {
            artist.isNotBlank() && title.isNotBlank() -> "$artist - $title"
            title.isNotBlank() -> title
            else -> artist
        }
    }

    internal fun copyTrackMetadataToClipboard(
        rawTitle: CharSequence?,
        rawArtist: CharSequence?,
        stationTitle: CharSequence? = null
    ): Boolean {
        val formatted = formatTrackSearchQuery(rawTitle, rawArtist, stationTitle) ?: return false
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Track", formatted))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            message("Copied: $formatted")
        }
        return true
    }

    internal fun buildYouTubeMusicSearchIntents(query: String): List<Intent> {
        val encoded = Uri.encode(query)
        val uri = Uri.parse("https://music.youtube.com/search?q=$encoded")
        return listOf(
            Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.youtube.music"),
            Intent(Intent.ACTION_VIEW, uri)
        )
    }

    internal fun buildSpotifySearchIntents(query: String): List<Intent> {
        val encoded = Uri.encode(query)
        return listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded"))
                .setPackage("com.spotify.music"),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/search/$encoded"))
        )
    }

    internal fun openTrackSearchInYouTubeMusic(
        rawTitle: CharSequence?,
        rawArtist: CharSequence?,
        stationTitle: CharSequence? = null
    ): Boolean {
        val query = formatTrackSearchQuery(rawTitle, rawArtist, stationTitle) ?: return false
        return launchFirstResolvableIntent(
            buildYouTubeMusicSearchIntents(query),
            "No app available to open YouTube Music"
        )
    }

    internal fun openTrackSearchInSpotify(
        rawTitle: CharSequence?,
        rawArtist: CharSequence?,
        stationTitle: CharSequence? = null
    ): Boolean {
        val query = formatTrackSearchQuery(rawTitle, rawArtist, stationTitle) ?: return false
        return launchFirstResolvableIntent(
            buildSpotifySearchIntents(query),
            "No app available to open Spotify"
        )
    }

    private fun launchFirstResolvableIntent(intents: List<Intent>, errorMessage: String): Boolean {
        for (intent in intents) {
            try {
                startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Try next fallback target (e.g. web URL if app is not installed).
            }
        }
        message(errorMessage)
        return false
    }

    protected fun animateStationArea(view: View, controls: View? = null) {
        stationArea = view
        browseControls = controls
    }

    protected fun openExpandedPlayer() {
        PhoneWheelTransition.prepare(
            stationArea, PhonePlayerActivity::class.java.name, enteringFromTop = true,
            sharedViews = playerTransitionViews,
            browseControls = browseControls,
        )
        startActivity(Intent(this, PhonePlayerActivity::class.java))
        overridePendingTransition(0, 0)
    }

    protected fun enableArtworkStationSwipe(
        view: View,
        expandOnTap: Boolean = false,
        onVerticalSwipe: ((Float) -> Unit)? = null,
    ) {
        val carousel = (view as? PhoneCarouselArtwork)?.also(artworkDestinations::add)
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeDistance = maxOf(dp(40), touchSlop * 2)
        val windowLocation = IntArray(2)
        var downFromLeft = 0f
        var downFromRight = 0f
        var downX = 0f
        var downY = 0f
        var horizontal = false
        var vertical = false
        var cancelled = false
        if (expandOnTap) view.setOnClickListener { openExpandedPlayer() }
        view.setOnTouchListener { target, event ->
            val dx = event.x - downX
            val dy = event.y - downY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    val decor = window.decorView
                    decor.getLocationOnScreen(windowLocation)
                    downFromLeft = event.rawX - windowLocation[0]
                    downFromRight = decor.width - downFromLeft
                    horizontal = false; vertical = false; cancelled = false
                    finishArtworkPreview()
                    if (onVerticalSwipe != null) target.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    cancelled = true
                    finishArtworkPreview()
                    carousel?.settle()
                }
                MotionEvent.ACTION_MOVE -> if (!cancelled) {
                    if (!horizontal && !vertical) {
                        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                            horizontal = true
                            target.parent.requestDisallowInterceptTouchEvent(true)
                        } else if (onVerticalSwipe != null && abs(dy) > touchSlop &&
                            abs(dy) > abs(dx)
                        ) {
                            vertical = true
                            target.parent.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    if (horizontal && ((if (dx < 0) next else previous).isEnabled || canSelectArtworkStation())) {
                        val step = if (dx < 0) -1 else 1
                        if (swipePreviewStep != step) {
                            swipePreviewStep = step
                            if (prefs.artworkTransitionsEnabled) updateCarouselPreview(step)
                        }
                        val room = if (dx < 0) downFromLeft else downFromRight
                        val turnDistance = minOf(target.width.toFloat(), room - touchSlop)
                            .coerceAtLeast(swipeDistance.toFloat())
                        if (previewChannelId != null) carousel?.drag(dx, prefs.artworkTransitionsEnabled, turnDistance)
                        else carousel?.settle()
                    } else carousel?.settle()
                }
                MotionEvent.ACTION_UP -> {
                    val button = if (dx < 0) next else previous
                    if (!cancelled && horizontal && abs(dx) >= swipeDistance &&
                        abs(dx) > abs(dy) && (button.isEnabled || canSelectArtworkStation())) {
                        val step = if (dx < 0) -1 else 1
                        if (prefs.artworkTransitionsEnabled) updateCarouselPreview(step)
                        finishArtworkPreview()
                        if (button.isEnabled) button.performClick()
                        else if (!selectArtworkStation(step)) carousel?.settle()
                    } else if (!cancelled && vertical && abs(dy) >= swipeDistance &&
                        abs(dy) > abs(dx)
                    ) {
                        finishArtworkPreview()
                        carousel?.settle()
                        onVerticalSwipe?.invoke(dy)
                    } else {
                        finishArtworkPreview()
                        carousel?.settle()
                        if (!cancelled && expandOnTap && !horizontal &&
                            abs(dx) <= touchSlop && abs(dy) <= touchSlop) target.performClick()
                    }
                }
            }
            true
        }
    }

    private fun canSelectArtworkStation(): Boolean {
        val c = controller ?: return false
        return (c.currentMediaItem == null || needsCastStationSelection()) && shownStation() != null &&
            c.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM) &&
            c.isCommandAvailable(Player.COMMAND_PREPARE)
    }

    private fun selectArtworkStation(step: Int): Boolean {
        val c = controller ?: return false
        val station = adjacentStation(step) ?: return false
        artworkDestinations.forEach { it.expectStation(step, prefs.artworkTransitionsEnabled) }
        castController.onExplicitStationSelection(station.channelId)
        val parent = prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
        val mediaId = RadioStation.scopedMediaId(station.sessionItemId, parent)
        c.setMediaItem(MediaItem.Builder().setMediaId(mediaId).build())
        c.prepare()
        return true
    }

    private fun castNavigationStationId(): String? =
        if (castController.isCasting()) {
            castController.pendingTargetStationId() ?: castController.activeLoadedStationId()
        } else null

    private fun needsCastStationSelection(): Boolean {
        val stationId = castNavigationStationId() ?: return false
        return stationId != activePlaybackStation()?.channelId
    }

    private fun navigateStation(step: Int) {
        if (needsCastStationSelection()) {
            if (canSelectArtworkStation()) selectArtworkStation(step)
            return
        }
        artworkDestinations.forEach {
            it.expectStation(if (step < 0) nextArtworkStep() else 1, prefs.artworkTransitionsEnabled)
        }
        castController.onExplicitQueueNavigation()
        if (step < 0) controller?.seekToNextMediaItem()
        else controller?.seekToPreviousMediaItem()
    }

    private var idleTraversalKey: String? = null
    private var idleTraversal = StationTraversal()

    private fun adjacentStation(step: Int): RadioStation? {
        val castStationId = castNavigationStationId()
        val current = (if (castStationId != null) repo.findById(castStationId) else shownStation())
            ?: return null
        val c = controller ?: return null
        if (c.currentMediaItem != null && !needsCastStationSelection()) {
            val rawIndex = if (step < 0) c.nextMediaItemIndex else c.previousMediaItemIndex
            val index = if (rawIndex in 0 until c.mediaItemCount) {
                rawIndex
            } else if (!prefs.randomStationOrder && c.mediaItemCount > 1) {
                val currentIndex = c.currentMediaItemIndex
                if (currentIndex in 0 until c.mediaItemCount) {
                    Math.floorMod(currentIndex - step, c.mediaItemCount)
                } else {
                    -1
                }
            } else {
                -1
            }
            if (index !in 0 until c.mediaItemCount) return null
            return repo.findByMediaId(c.getMediaItemAt(index).mediaId)
                ?.takeUnless { it.channelId == current.channelId }
        }
        val members = collectionMembers(prefs.activeBrowseParent).toMutableList()
        if (members.none { it.channelId == current.channelId }) members.add(current)
        val ids = members.map { it.channelId }
        if (ids.size < 2) return null
        val targetId = if (prefs.randomStationOrder) {
            val parent = prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
            val saved = getSharedPreferences("station_navigation", MODE_PRIVATE).getString("state", null)
            val key = "$parent:$saved:$ids"
            if (idleTraversalKey != key) {
                idleTraversalKey = key
                idleTraversal = StationTraversal()
                runCatching {
                    if (saved == null || saved.length > CatalogLimits.MAX_BYTES) return@runCatching
                    val value = org.json.JSONObject(saved)
                    if (value.optString("parent") != parent) return@runCatching
                    fun strings(name: String, limit: Int): List<String> {
                        val array = value.optJSONArray(name) ?: return emptyList()
                        require(array.length() <= limit)
                        return (0 until array.length()).mapNotNull {
                            (array.opt(it) as? String)?.takeIf { id ->
                                id.isNotBlank() && id.length <= CatalogLimits.MAX_ID
                            }
                        }
                    }
                    idleTraversal.restore(StationTraversal.Snapshot(
                        strings("history", 512), value.optInt("cursor", -1),
                        strings("remaining", CatalogLimits.MAX_CATALOG_STATIONS),
                        strings("pool", CatalogLimits.MAX_CATALOG_STATIONS)
                    ))
                }
            }
            if (step < 0) idleTraversal.peekNext(ids, current.channelId)
            else idleTraversal.peekPrevious(ids.toSet(), current.channelId)
        } else {
            idleTraversalKey = null
            ids[Math.floorMod(ids.indexOf(current.channelId) - step, ids.size)]
        }
        return members.firstOrNull { it.channelId == targetId && it.channelId != current.channelId }
    }

    private fun nextArtworkStep(): Int {
        if (!prefs.randomStationOrder) return -1
        val currentId = castNavigationStationId() ?: LivePlaybackHub.snapshot().activeChannelId ?: return -1
        val targetId = adjacentStation(-1)?.channelId ?: return -1
        val members = collectionMembers(prefs.activeBrowseParent)
        val currentIndex = members.indexOfFirst { it.channelId == currentId }
        val targetIndex = members.indexOfFirst { it.channelId == targetId }
        return if (currentIndex >= 0 && targetIndex >= 0 && targetIndex < currentIndex) 1 else -1
    }

    private fun stationPreviewDrawable(station: RadioStation): Drawable =
        PhoneStationArtwork(station.title)

    private fun stationArtworkUri(station: RadioStation?): Uri? {
        val uri = station?.let { metadata.phoneStationArtworkUri(this, prefs, it) }
            ?: return null
        return uri.takeIf {
            prefs.onlineArtworkEnabled || it.scheme == "file" || it.scheme == "content"
        }
    }

    private fun updateCarouselPreview(step: Int) {
        val station = adjacentStation(step)
        if (station?.channelId == previewChannelId && displayedPreviewStep == step && previewJob != null) return
        previewJob?.cancel()
        previewChannelId = station?.channelId
        displayedPreviewStep = step
        val uri = stationArtworkUri(station)
        val trackUri = station?.channelId?.let(::cachedCoverUri)
        val cached = BitmapArtworkLoader.cachedImage(this, trackUri ?: uri)
        showAdjacentCover(step, station, cached ?: station?.let(::stationPreviewDrawable))
        previewJob = if (cached == null && uri != null && swipePreviewStep == step) {
            lifecycleScope.launch {
                val image = BitmapArtworkLoader.loadStationPreview(this@PhonePlaybackActivity, uri)
                if (image != null && swipePreviewStep == step && previewChannelId == station?.channelId) {
                    showAdjacentCover(step, station, image)
                }
            }
        } else null
    }

    private fun cachedCoverUri(stationId: String, expectedRawText: String? = null): Uri? =
        rememberedTrackArtwork.get(stationId)?.takeIf { entry ->
            (expectedRawText == null || entry.rawText == expectedRawText) &&
                prefs.onlineArtworkEnabled && !artworkHidden && BitmapArtworkLoader.hasCachedImage(entry.uri)
        }?.uri

    private fun showAdjacentCover(step: Int, station: RadioStation?, image: Drawable?) {
        artworkDestinations.forEach { carousel ->
            carousel.setAdjacentPreview(step, station?.channelId, image)
        }
    }

    private fun finishArtworkPreview() {
        swipePreviewStep = 0
        displayedPreviewStep = 0
        previewChannelId = null
        previewJob?.cancel()
        previewJob = null
    }

    protected fun buildPlayerHeader(split: Boolean = false, restoreLibrary: (() -> Unit)? = null): View {
        val expanded = restoreLibrary != null
        val row = PhoneUi.row(this)
        val restore = PhoneUi.row(this).apply {
            minimumHeight = dp(48); isClickable = true; isFocusable = true
            background = PhoneUi.rippleSurface(this@PhonePlaybackActivity, PhoneUi.CANVAS, 12)
            contentDescription = if (expanded) "Restore station library" else "Expand player"
            PhoneUi.exposeButtonRole(this)
            fun navigate() {
                if (restoreLibrary != null) restoreLibrary() else openExpandedPlayer()
            }
            setOnClickListener { navigate() }
            addView(PhoneUi.icon(this@PhonePlaybackActivity,
                if (expanded) R.drawable.phone_ic_view_restore else R.drawable.phone_ic_view_expand, "").apply {
                setPadding(dp(10), dp(10), dp(10), dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; isFocusable = false
                setOnClickListener { navigate() }
            })
            addView(PhoneUi.text(this@PhonePlaybackActivity, if (expanded) "Library" else "Player").apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        val artworkActions = if (split) {
            row.addView(PhoneUi.text(this, "Streaming Radio", 20f).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(buildSecondaryActions(compact = true))
            PhoneUi.row(this).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
            }
        } else {
            row.addView(restore, LinearLayout.LayoutParams(0, -2, 1f))
            headerRestoreView = restore
            val brand = PhoneUi.text(this, getString(R.string.app_name), 20f).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            headerTitleBrandView = brand
            row.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
            row
        }
        artVisibility = PhoneUi.icon(this, R.drawable.phone_ic_track_art_hide, "Hide artwork").apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                displayPreferences.edit().putBoolean("hide_art", !artworkHidden).apply(); refreshPlaybackUi()
            }
        }
        artworkActions.addView(artVisibility)
        val refreshBox = FrameLayout(this)
        artRefreshBoxView = refreshBox
        artRefresh = PhoneUi.icon(this, R.drawable.phone_ic_artwork_refresh, "Refresh track artwork").apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { refreshArtwork() }
        }
        refreshBox.addView(artRefresh)
        artLoading = PhoneGradientLoadingView(this).apply {
            artRefresh?.let { bindIdleIndicator(it) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setLoading(false)
        }
        refreshBox.addView(artLoading, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
        artworkActions.addView(refreshBox, LinearLayout.LayoutParams(dp(48), dp(48)))
        val castBtn = castController.createButton(artworkActions)
        castButtonView = castBtn
        PhoneCastUi.introduce(this, castBtn)
        return row
    }

    private fun refreshArtwork() {
        val id = LivePlaybackHub.snapshot().activeChannelId ?: return
        val c = controller ?: return
        if (!c.isSessionCommandAvailable(StreamingRadioService.CMD_REFRESH_ARTWORK)) return
        val future = c.sendCustomCommand(StreamingRadioService.CMD_REFRESH_ARTWORK, Bundle().apply { putString("channelId", id) })
        future.addListener({
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@addListener
            runCatching { future.get() }.onSuccess {
                if (it.resultCode != SessionResult.RESULT_SUCCESS) message("Artwork could not be refreshed.")
            }.onFailure { message("Artwork could not be refreshed.") }
        }, ContextCompat.getMainExecutor(this))
    }

    private data class PlaybackArtworkRequest(
        val stationId: String?,
        val stationName: String?,
        val images: ArtworkRequest
    )

    protected fun loadArt(
        target: ImageView,
        station: RadioStation? = shownStation(),
        useTrackArtwork: Boolean = true,
        fallbackName: String? = station?.title
    ) {
        val request = artworkRequest(station, useTrackArtwork, fallbackName)
        bindArtwork(target, request)
    }

    private fun artworkRequest(
        station: RadioStation?,
        useTrackArtwork: Boolean,
        fallbackName: String?
    ): PlaybackArtworkRequest {
        val session = LivePlaybackHub.snapshot()
        val placeholder = ArtworkRequest(
            primary = null,
            fallback = null,
            placeholderResId = playbackArtworkPlaceholder,
            animate = prefs.artworkTransitionsEnabled,
            fallbackDrawable = fallbackName?.let(::PhoneStationArtwork),
            showFallbackWhileLoading = true
        )
        val images = if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            placeholder.copy(
                primary = trackArtworkUri(session, station, useTrackArtwork),
                fallback = stationArtworkUri(station)
            )
        } else {
            placeholder
        }
        return PlaybackArtworkRequest(station?.channelId, fallbackName, images)
    }

    private fun trackArtworkUri(
        session: PlaybackSessionState,
        station: RadioStation?,
        useTrackArtwork: Boolean
    ): Uri? {
        val remote = activeCastMetadata(station?.channelId)
        if (remote?.announcementExplicitlyCleared == true) return null
        val localStationMatches = station?.channelId != null &&
            station.channelId == session.activeChannelId
        val remoteTrack = remote?.announcement
        val localTrack = session.announcement.takeIf {
            localStationMatches && !session.isTuning
        }
        val tracksAgree = localStationMatches &&
            (remoteTrack == null || (localTrack != null && localTrack.rawText == remoteTrack.rawText))
        val artworkUrl = when {
            remote?.artworkExplicitlyCleared == true -> null
            remoteTrack != null -> remote?.artworkUri ?: session.artworkUri.takeIf { tracksAgree }
            localStationMatches -> session.artworkUri
            else -> null
        }

        if (!useTrackArtwork || !prefs.onlineArtworkEnabled || artworkHidden) return null

        // Retain a cached cover only for the SAME track while a fresh image is still pending.
        if (remoteTrack == null && localStationMatches && session.isArtworkPending() && artworkUrl == null) {
            val expectedRaw = localTrack?.rawText
            return if (expectedRaw != null) {
                station?.channelId?.let { cachedCoverUri(it, expectedRaw) }
            } else {
                null
            }
        }

        val announcement = remoteTrack ?: localTrack
        val hasBroadcasterArtwork = remoteTrack == null && localStationMatches &&
            announcement != null && artworkUrl != null
        if ((announcement?.isMusicTrack != true && !hasBroadcasterArtwork) || artworkUrl == null) return null
        return Uri.parse(artworkUrl).also { uri ->
            station?.let {
                rememberedTrackArtwork.put(it.channelId, RememberedCover(announcement.rawText, uri))
            }
        }
    }

    private fun bindArtwork(target: ImageView, request: PlaybackArtworkRequest) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            if (target.drawable == null) {
                val placeholder = request.images.fallbackDrawable
                if (placeholder == null) {
                    target.setImageResource(request.images.placeholderResId)
                } else {
                    target.setImageDrawable(placeholder)
                }
            }
            return
        }

        val carousel = target as? PhoneCarouselArtwork
        carousel?.stationChanged(
            request.stationId,
            request.stationName,
            prefs.artworkTransitionsEnabled && hasWindowFocus()
        )
        val allowArtworkFade = request.images.animate && (carousel == null || !carousel.isMoving)
        BitmapArtworkLoader.into(
            scope = lifecycleScope,
            request = request.images.copy(animate = allowArtworkFade),
            target = target
        )
    }

    private data class FavoritePresentation(
        val icon: Int,
        val selected: Boolean,
        val enabled: Boolean,
        val action: String
    )

    private fun favoritePresentation(station: RadioStation?): FavoritePresentation {
        val selected = station?.channelId in prefs.starredIds
        return FavoritePresentation(
            icon = if (selected) favoriteSelectedIcon else favoriteUnselectedIcon,
            selected = selected,
            enabled = station != null,
            action = if (selected) "Remove station from Favorites" else "Add station to Favorites"
        )
    }

    private fun bindFavorite(presentation: FavoritePresentation) {
        favorite.apply {
            setImageResource(presentation.icon)
            imageTintList = ColorStateList.valueOf(PhoneUi.TEXT)
            isSelected = presentation.selected
            isEnabled = presentation.enabled
            contentDescription = presentation.action
        }
    }

    private fun buildMiniPlayer(): View {
        val row = PhoneUi.row(this).apply {
            tag = "phone_mini_player"; minimumHeight = dp(88)
            setPadding(0, dp(8), 0, dp(8)); isClickable = true; isFocusable = true
            background = PhoneUi.rippleSurface(this@PhonePlaybackActivity, PhoneUi.CANVAS, 12)
            PhoneUi.exposeButtonRole(this)
            contentDescription = "Expand player"
            setOnClickListener { openExpandedPlayer() }
        }
        miniArt = PhoneCarouselArtwork(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = PhoneUi.shape(context, PhoneUi.SURFACE, 10)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        miniArt?.let { enableArtworkStationSwipe(it, expandOnTap = true) }
        row.addView(miniArt, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(12) })
        val text = PhoneUi.column(this)
        miniTitle = PhoneUi.text(this, size = 18f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        miniArtist = PhoneUi.text(this, size = 16f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        miniStation = PhoneUi.text(this, size = 14f, muted = true)
        listOf(miniTitle, miniArtist, miniStation).forEach { text.addView(it) }
        miniArt?.attachDetails(*listOfNotNull(miniTitle, miniArtist, miniStation).toTypedArray())
        playerTransitionViews = listOfNotNull(miniArt, miniTitle, miniArtist, miniStation)
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f)); mini = row
        return row
    }

    private fun buildSecondaryActions(compact: Boolean): View {
        val secondary = PhoneUi.row(this).apply { tag = "phone_secondary_actions" }
        fun action(drawable: Int, caption: String, click: () -> Unit): LinearLayout = PhoneUi.column(this).apply {
            gravity = Gravity.CENTER; minimumHeight = dp(if (compact) 48 else 64)
            val button = PhoneUi.icon(this@PhonePlaybackActivity, drawable, caption).apply {
                setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { click() }
            }
            addView(button)
            if (!compact) addView(PhoneUi.text(this@PhonePlaybackActivity, caption, 12f).apply {
                gravity = Gravity.CENTER; maxLines = 2; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            isClickable = true
            isFocusable = false
            setOnClickListener { if (button.isEnabled) button.performClick() }
        }
        fun actionParams() = if (compact) LinearLayout.LayoutParams(dp(48), dp(48))
            else LinearLayout.LayoutParams(0, -2, 1f)
        val settingsAction = action(R.drawable.phone_ic_settings_gear, "Settings") {
            startActivity(Intent(this, PhoneSettingsActivity::class.java))
        }.apply {
            tag = "phone_dock_settings_action"
        }
        settingsActionView = settingsAction
        secondary.addView(settingsAction, actionParams())
        val shuffleAction = action(R.drawable.ic_play_mode_ordered_phone, prefs.playMode.label) { toggleShuffle() }
        shuffle = shuffleAction.getChildAt(0) as ImageButton
        shuffleLabel = shuffleAction.getChildAt(1) as? TextView
        shuffle.apply {
            tag = "phone_locked_a_shuffle"; imageTintList = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(if (compact) 9 else 12), dp(8), dp(if (compact) 9 else 12), dp(8))
        }
        secondary.addView(shuffleAction, actionParams())
        val favoriteAction = action(favoriteUnselectedIcon, "Favorite station") {
            shownStation()?.let { prefs.toggleStar(it.channelId); refreshPlaybackUi() }
        }
        favorite = favoriteAction.getChildAt(0) as ImageButton
        secondary.addView(favoriteAction, actionParams())
        return secondary
    }

    private fun buildDock(): View {
        val split = splitTransportHost != null
        val controls = PhoneUi.column(this)
        if (!split) {
            controls.addView(PhoneUi.divider(this))
            controls.addView(buildSecondaryActions(compact = false))
        }
        val transport = PhoneUi.row(this).apply {
            tag = "phone_primary_transport"
            if (split) gravity = Gravity.CENTER
            else setPadding(0, dp(4), 0, 0)
        }
        previous = PhoneUi.icon(this, R.drawable.ic_transport_previous, "Previous station", if (split) 52 else 64).apply {
            val padding = dp(if (split) 11 else 16)
            setPadding(padding, padding, padding, padding)
            setOnClickListener { navigateStation(1) }
        }
        play = PhoneUi.icon(this, R.drawable.ic_transport_play, "Play", if (split) 56 else 76).apply {
            val padding = dp(if (split) 15 else 22)
            setPadding(padding, padding, padding, padding)
            setOnClickListener { togglePlayback() }
        }
        next = PhoneUi.icon(this, R.drawable.ic_transport_next, "Next station", if (split) 52 else 64).apply {
            val padding = dp(if (split) 11 else 16)
            setPadding(padding, padding, padding, padding)
            setOnClickListener { navigateStation(-1) }
        }
        listOf(previous to 1.35f, play to 0.9f, next to 1.35f).forEach { (button, weight) ->
            transport.addView(FrameLayout(this).apply {
                isClickable = true
                isFocusable = false
                setOnClickListener { if (button.isEnabled) button.performClick() }
                addView(button, FrameLayout.LayoutParams(button.layoutParams.width, button.layoutParams.height, Gravity.CENTER))
            }, if (split) LinearLayout.LayoutParams(dp(if (button === play) 68 else 96), dp(56))
                else LinearLayout.LayoutParams(0, dp(88), weight))
        }
        controls.addView(transport); return controls
    }

    private fun toggleShuffle() {
        val c = controller ?: return
        if (!c.isSessionCommandAvailable(SHUFFLE)) return
        val future = c.sendCustomCommand(SHUFFLE, Bundle.EMPTY)
        future.addListener({
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@addListener
            runCatching { future.get() }.onSuccess {
                if (it.resultCode != SessionResult.RESULT_SUCCESS) message("Play mode could not be changed.")
                refreshPlaybackUi()
            }.onFailure { message("Play mode could not be changed.") }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun togglePlayback() {
        if (castController.isCasting()) {
            castController.toggleRemotePlayback()
            return
        }
        val c = controller
        if (c == null) {
            if (castController.canRetryCast() || castController.hasOwnableCastSession()) {
                castController.toggleRemotePlayback()
            }
            return
        }
        val displayed = shownStation()
        val currentStation = activePlaybackStation()
        val canResumeCurrent = c.currentMediaItem != null &&
            (displayed == null || currentStation == null || currentStation.channelId == displayed.channelId)
        when {
            c.playWhenReady -> c.pause()
            castController.canRetryCast() || castController.hasOwnableCastSession() ->
                castController.toggleRemotePlayback()
            canResumeCurrent -> c.play()
            else -> displayed?.let { playStation(it, prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }) }
        }
    }

    protected fun refreshPlaybackUi() {
        val session = LivePlaybackHub.snapshot()
        if (!contentReady) return

        val playback = controller
        val station = shownStation()
        bindFavorite(favoritePresentation(station))
        renderPlayMode(playback)
        renderTransport(playback, station)
        renderStatus()
        renderArtworkActions(playback, session)
        renderMiniPlayer(station)
        renderContent()
    }

    private fun renderPlayMode(playback: MediaController?) {
        val mode = prefs.playMode
        val followingMode = mode.next(prefs.mostListenedModeEnabled)
        val icon = when (mode) {
            QueuePlayMode.SHUFFLE -> R.drawable.ic_play_mode_shuffle_phone
            QueuePlayMode.MOST_LISTENED -> R.drawable.ic_play_mode_most_listened_phone
            QueuePlayMode.SAVED_ORDER -> R.drawable.ic_play_mode_ordered_phone
        }
        shuffle.setImageResource(icon)
        shuffleLabel?.apply {
            text = mode.label
            setTextColor(PhoneUi.TEXT)
        }
        androidx.appcompat.widget.TooltipCompat.setTooltipText(shuffle, "Play mode: ${mode.label}")
        shuffle.isSelected = mode != QueuePlayMode.SAVED_ORDER
        shuffle.isEnabled = playback?.isSessionCommandAvailable(SHUFFLE) == true
        shuffle.contentDescription = if (shuffle.isEnabled) {
            "Play mode: ${mode.label}. Change to ${followingMode.label}."
        } else {
            "Play mode unavailable"
        }
    }

    private fun renderTransport(playback: MediaController?, station: RadioStation?) {
        val theme = AppearanceTheme.current(this)
        play.background = PhoneUi.rippleSurface(this, theme.accent, 80, darkRipple = true)
        play.imageTintList = ColorStateList.valueOf(theme.onAccent)
        val playing = if (castController.isCasting()) {
            castController.isRemotePlaying()
        } else {
            playback?.playWhenReady == true
        }
        play.setImageResource(if (playing) R.drawable.ic_transport_pause else R.drawable.ic_transport_play)
        play.contentDescription = if (playing) "Pause" else "Play"
        play.isEnabled = castController.isCasting() || castController.canRetryCast() ||
            castController.hasOwnableCastSession() ||
            (playback != null && (playback.currentMediaItem != null || station != null))
        if (needsCastStationSelection()) {
            val canSelect = canSelectArtworkStation()
            previous.isEnabled = canSelect && adjacentStation(1) != null
            next.isEnabled = canSelect && adjacentStation(-1) != null
        } else {
            previous.isEnabled = playback?.currentMediaItem != null &&
                playback.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            next.isEnabled = playback?.currentMediaItem != null &&
                playback.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }
        listOf(play, previous, next, shuffle, favorite).forEach { button ->
            button.alpha = if (button.isEnabled) 1f else .35f
            (button.parent as? View)?.isEnabled = button.isEnabled
        }
    }

    protected fun setEmptyLibraryHeaderMode(empty: Boolean) {
        headerRestoreView?.visibility = if (empty) View.GONE else View.VISIBLE
        headerTitleBrandView?.visibility = if (empty) View.VISIBLE else View.GONE
        artVisibility?.visibility = if (empty) View.GONE else View.VISIBLE
        artRefreshBoxView?.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun renderArtworkActions(playback: MediaController?, session: PlaybackSessionState) {
        artVisibility?.apply {
            isSelected = artworkHidden
            contentDescription = if (artworkHidden) "Show artwork" else "Hide artwork"
            alpha = if (artworkHidden) .55f else 1f
        }
        val loading = prefs.onlineArtworkEnabled && session.artworkBusy
        artRefresh?.apply {
            contentDescription = if (loading) "Loading artwork" else "Refresh track artwork"
            visibility = View.VISIBLE
            val track = session.announcement
            isEnabled = playback?.isSessionCommandAvailable(StreamingRadioService.CMD_REFRESH_ARTWORK) == true &&
                session.activeChannelId != null && prefs.onlineArtworkEnabled && !loading &&
                track?.isMusicTrack == true && !track.performer.isNullOrBlank() && !track.trackTitle.isNullOrBlank()
        }
        artLoading?.setLoading(loading, if (artRefresh?.isEnabled == true) 1f else .35f)
    }

    private fun renderMiniPlayer(station: RadioStation?) {
        mini?.visibility = if (station == null || castController.isCasting()) View.GONE else View.VISIBLE
        val lines = trackText()
        miniArt?.let { artwork ->
            loadArt(artwork)
            val headline = lines.headline.ifBlank { station?.title.orEmpty() }
            val stationTitle = station?.title.orEmpty()
            artwork.displayDetails {
                miniTitle?.text = headline
                miniArtist?.text = lines.detail
                miniArtist?.visibility = if (lines.detail.isBlank()) View.GONE else View.VISIBLE
                miniStation?.text = stationTitle
            }
        }
    }

    private fun renderStatus() {
        val notice = statusText()
        if (status.text.toString() != notice) status.text = notice
        status.visibility = if (notice.isBlank()) View.INVISIBLE else View.VISIBLE
    }

    private fun statusText(): String {
        if (sessionConnectionFailed) return "Playback connection unavailable"
        val session = LivePlaybackHub.snapshot()
        return phonePlaybackStatusLabel(
            session.effectivePhase,
            hasCurrentStreamFormat = session.audioSpecs != null,
            offline = session.offline
        ) ?: session.missingTrackNotice(SystemClock.elapsedRealtime()).orEmpty()
    }

    companion object {
        val SHUFFLE = SessionCommand(StreamingRadioService.CMD_ID_MODE_CYCLE, Bundle.EMPTY)
    }
}
