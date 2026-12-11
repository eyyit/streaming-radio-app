package com.impostorlabs.streamingradio.phone

import android.animation.ValueAnimator
import android.graphics.Typeface
import android.text.TextUtils
import android.view.KeyEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.*
import androidx.core.animation.doOnEnd
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.R.drawable.ic_star_filled as favoriteSelectedIcon
import com.impostorlabs.streamingradio.R.drawable.ic_star_outline as favoriteUnselectedIcon
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object StationStatePayload
private object StationArtworkPayload

private enum class StationFavoritePresentation(
    val icon: Int,
    private val selected: Boolean,
    private val describeAction: (String) -> String
) {
    NOT_FAVORITE(
        icon = favoriteUnselectedIcon,
        selected = false,
        describeAction = { title -> "Add $title to Favorites" }
    ),
    FAVORITE(
        icon = favoriteSelectedIcon,
        selected = true,
        describeAction = { title -> "Remove $title from Favorites" }
    );

    fun render(button: ImageButton, stationTitle: String) {
        button.setImageResource(icon)
        button.isSelected = selected
        button.contentDescription = describeAction(stationTitle)
    }

    companion object {
        fun from(isFavorite: Boolean): StationFavoritePresentation = when (isFavorite) {
            true -> FAVORITE
            false -> NOT_FAVORITE
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class PhoneStationAdapter(
    private val owner: LifecycleOwner,
    private val prefs: AppPreferences,
    private val repo: StationCatalog,
    private val compact: Boolean = false,
    private val showStreamUrl: Boolean = false,
    private val artworkCache: PhoneStationArtworkCache = PhoneStationArtworkCache(
        owner as android.content.Context,
        owner.lifecycleScope
    ),
    private val play: (RadioStation) -> Unit
) : RecyclerView.Adapter<PhoneStationAdapter.Holder>() {
    var explicitSelectionVersion = 0L
        private set
    var explicitStationId: String? = null
        private set
    private var stations = emptyList<RadioStation>()
    private var artworkWindow = emptyList<RadioStation>()
    private var artworkResolution: Job? = null
    private val metadata = SessionMetadataComposer(owner as android.content.Context, prefs)
    private var lastFavorites = prefs.starredIds
    private var lastStationId = LivePlaybackHub.snapshot().activeChannelId
    private var lastNowPlaying = LivePlaybackHub.snapshot().announcement
    private var lastArtworkLoading = com.impostorlabs.streamingradio.playback.StationArtworkStore.loading.value
    private var lastOnlineArtworkEnabled = prefs.onlineArtworkEnabled
    private var lastRepositoryRevision = repo.revisions.value
    private var lastAccent = AppearanceTheme.current(owner as android.content.Context).accent
    private val trackedArtworkUris = mutableMapOf<String, MutableSet<String>>()
    private var lastArtworkPreferences = emptyMap<String, String>()

    private fun artworkPreferenceKey(station: RadioStation): String =
        "${prefs.onlineArtworkEnabled}:${prefs.customArtworkPath(station.channelId)}:" +
            com.impostorlabs.streamingradio.playback.StationArtworkStore.selectionFingerprint(
                owner as android.content.Context, station
            )

    init {
        artworkCache.onLoaded = ::onArtworkLoaded
    }

    private fun onArtworkLoaded(uri: android.net.Uri) {
        val ids = trackedArtworkUris.remove(uri.toString()) ?: return
        ids.forEach { id ->
            val position = positionOf(id)
            if (position >= 0) notifyItemChanged(position, StationArtworkPayload)
        }
    }

    private fun trackArtworkUri(stationId: String, uri: android.net.Uri) {
        trackedArtworkUris.getOrPut(uri.toString()) { mutableSetOf() }.add(stationId)
    }

    fun update(values: List<RadioStation>) {
        val session = LivePlaybackHub.snapshot()
        val oldStations = stations
        val favorites = prefs.starredIds
        val stationId = session.activeChannelId
        val nowPlaying = session.announcement
        val artworkLoading = com.impostorlabs.streamingradio.playback.StationArtworkStore.loading.value
        val onlineArtworkEnabled = prefs.onlineArtworkEnabled
        val artworkPreferences = values.associate { it.channelId to artworkPreferenceKey(it) }

        if (oldStations != values) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = oldStations.size
                override fun getNewListSize() = values.size
                override fun areItemsTheSame(oldPosition: Int, newPosition: Int) =
                    oldStations[oldPosition].channelId == values[newPosition].channelId
                override fun areContentsTheSame(oldPosition: Int, newPosition: Int) =
                    oldStations[oldPosition] == values[newPosition]
            })
            stations = values
            diff.dispatchUpdatesTo(this)
        }

        val changedIds = mutableSetOf<String>()
        val artworkChangedIds = mutableSetOf<String>()
        artworkPreferences.forEach { (id, key) ->
            if (id in lastArtworkPreferences && lastArtworkPreferences[id] != key) {
                changedIds += id
                artworkChangedIds += id
            }
        }
        changedIds += lastFavorites - favorites
        changedIds += favorites - lastFavorites
        if (lastStationId != stationId || lastNowPlaying != nowPlaying) {
            lastStationId?.let(changedIds::add)
            stationId?.let(changedIds::add)
        }
        val finishedArtwork = lastArtworkLoading - artworkLoading
        changedIds += finishedArtwork
        artworkChangedIds += finishedArtwork
        changedIds += artworkLoading - lastArtworkLoading
        val reloadArtworkIds = artworkChangedIds.toSet()
        if (reloadArtworkIds.isNotEmpty()) {
            val reloadStations = values.filter { it.channelId in reloadArtworkIds }
            owner.lifecycleScope.launch {
                val pairs = withContext(ArtworkWorkScheduler.dispatcher) {
                    reloadStations.mapNotNull { st ->
                        metadata.phoneStationArtworkUri(owner as android.content.Context, prefs, st)
                            ?.let { Triple(st.channelId, it, metadata.stationArtworkUri(st)) }
                    }
                }
                pairs.forEach { (id, uri, fallback) ->
                    artworkCache.registerFallback(uri, fallback)
                    trackArtworkUri(id, uri)
                    artworkCache.ensureLoaded(uri)
                }
            }
        }
        if (lastOnlineArtworkEnabled != onlineArtworkEnabled) {
            changedIds += values.map { it.channelId }
            artworkChangedIds += values.map { it.channelId }
        }
        if (lastRepositoryRevision != repo.revisions.value) {
            val favoriteIds = values.asSequence().map { it.channelId }
                .filter { it in favorites }.toList()
            changedIds += favoriteIds
            artworkChangedIds += favoriteIds
        }
        val accent = AppearanceTheme.current(owner as android.content.Context).accent
        if (lastAccent != accent) stationId?.let(changedIds::add)
        if (oldStations != values || lastArtworkLoading != artworkLoading ||
            lastOnlineArtworkEnabled != onlineArtworkEnabled || lastRepositoryRevision != repo.revisions.value ||
            lastArtworkPreferences != artworkPreferences
        ) artworkWindow = emptyList()
        changedIds.forEach { id ->
            val position = positionOf(id)
            if (position >= 0) notifyItemChanged(position,
                if (id in artworkChangedIds) StationArtworkPayload else StationStatePayload)
        }

        lastFavorites = favorites
        lastStationId = stationId
        lastNowPlaying = nowPlaying
        lastArtworkLoading = artworkLoading
        lastOnlineArtworkEnabled = onlineArtworkEnabled
        lastRepositoryRevision = repo.revisions.value
        lastAccent = accent
        lastArtworkPreferences = artworkPreferences
    }

    override fun getItemCount() = stations.size

    fun positionOf(id: String) = stations.indexOfFirst { it.channelId == id }

    fun prefetchAhead(first: Int, last: Int, backwards: Boolean = false) {
        if (stations.isEmpty()) return
        val start = first.coerceAtLeast(0).coerceAtMost(stations.lastIndex)
        val end = last.coerceAtLeast(start).coerceAtMost(minOf(stations.lastIndex, start + PREFETCH_ROWS - 1))
        val positions = if (backwards) end downTo start else start..end
        val window = positions.map(stations::get)
        if (artworkWindow == window) return
        artworkWindow = window
        artworkResolution?.cancel()
        artworkResolution = owner.lifecycleScope.launch {
            val pairs = withContext(ArtworkWorkScheduler.dispatcher) {
                window.mapNotNull { st ->
                    metadata.phoneStationArtworkUri(owner as android.content.Context, prefs, st)
                        ?.let { Triple(st.channelId, it, metadata.stationArtworkUri(st)) }
                }
            }
            pairs.forEach { (id, uri, fallback) ->
                artworkCache.registerFallback(uri, fallback)
                trackArtworkUri(id, uri)
            }
            artworkCache.prefetch(pairs.map { it.second })
        }
    }

    suspend fun prepareInitialArtwork(first: Int, last: Int, center: Int) {
        if (stations.isEmpty()) return
        val start = first.coerceAtLeast(0).coerceAtMost(stations.lastIndex)
        val end = last.coerceAtLeast(start).coerceAtMost(stations.lastIndex)
        val positions = (start..end).sortedBy { kotlin.math.abs(it - center) }
        val window = positions.map(stations::get)
        val pairs = withContext(ArtworkWorkScheduler.dispatcher) {
            window.mapNotNull { st ->
                metadata.phoneStationArtworkUri(owner as android.content.Context, prefs, st)
                    ?.let { Triple(st.channelId, it, metadata.stationArtworkUri(st)) }
            }
        }
        val uris = pairs.map { it.second }
        pairs.forEach { (_, uri, fallback) -> artworkCache.registerFallback(uri, fallback) }
        uris.forEach { artworkCache.restore(it) }
        pairs.forEach { (id, uri, _) -> trackArtworkUri(id, uri) }
        artworkCache.prefetch(uris)
    }

    fun refreshRange(first: Int, last: Int) {
        if (stations.isEmpty()) return
        val start = first.coerceAtLeast(0).coerceAtMost(stations.lastIndex)
        val end = last.coerceAtLeast(start).coerceAtMost(stations.lastIndex)
        notifyItemRangeChanged(start, end - start + 1, StationArtworkPayload)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        val wrapper = PhoneUi.column(c).apply {
            if (compact) layoutParams = RecyclerView.LayoutParams(-1, -2)
        }
        val row = PhoneUi.row(c).apply {
            minimumHeight = PhoneUi.dp(c, if (compact) 48 else 56)
            background = PhoneUi.rippleSurface(c, PhoneUi.CANVAS, 8)
        }
        val selected = View(c)
        row.addView(selected, LinearLayout.LayoutParams(PhoneUi.dp(c, 3), PhoneUi.dp(c, 48)))
        val art = FrameLayout(c).apply {
            background = PhoneUi.shape(c, PhoneUi.SURFACE, 8)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val initials = PhoneUi.text(c, size = 18f).apply { gravity = Gravity.CENTER }
        val logo = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        art.addView(initials, FrameLayout.LayoutParams(-1, -1)); art.addView(logo, FrameLayout.LayoutParams(-1, -1))
        row.addView(art, LinearLayout.LayoutParams(PhoneUi.dp(c, 40), PhoneUi.dp(c, 40)).apply {
            marginStart = PhoneUi.dp(c, 10); marginEnd = PhoneUi.dp(c, 12)
        })
        val text = PhoneUi.column(c)
        val title = PhoneUi.text(c, size = 18f).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTypeface(typeface, Typeface.BOLD)
        }
        val subtitle = PhoneUi.text(c, size = 14f, muted = true).apply { maxLines = if (compact) 1 else 2; ellipsize = TextUtils.TruncateAt.END }
        text.addView(title); text.addView(subtitle)
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        val heart = PhoneUi.icon(
            c,
            StationFavoritePresentation.NOT_FAVORITE.icon,
            "Favorite station"
        ).apply {
            setPadding(PhoneUi.dp(c, 8), PhoneUi.dp(c, 8), PhoneUi.dp(c, 8), PhoneUi.dp(c, 8))
        }
        row.addView(heart)
        row.isClickable = true; row.isFocusable = true
        wrapper.addView(row); wrapper.addView(PhoneUi.divider(c))
        return Holder(wrapper, row, selected, title, subtitle, initials, logo, heart)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        bind(holder, position, refreshArtwork = false)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        bind(holder, position, refreshArtwork = StationArtworkPayload in payloads)
    }

    private fun bind(holder: Holder, position: Int, refreshArtwork: Boolean) {
        val session = LivePlaybackHub.snapshot()
        val station = stations[position]; val playing = station.channelId == session.activeChannelId
        holder.row.tag = "phone_station_${station.channelId}"
        holder.row.isSelected = playing
        ViewCompat.setStateDescription(holder.row, if (playing) "Current station" else null)
        holder.title.text = station.title
        val now = session.announcement
        val subtitleText = when {
            showStreamUrl -> station.streamUri
            repo.isDetachedStarred(station.channelId) -> "Not in current playlists"
            playing && !now?.trackTitle.isNullOrBlank() -> listOfNotNull(now?.trackTitle, now?.performer).joinToString(" — ")
            else -> station.category.takeUnless { it.isBlank() || it.equals("Playlist", ignoreCase = true) }.orEmpty()
        }
        holder.subtitle.text = subtitleText
        holder.subtitle.visibility = if (subtitleText.isBlank()) View.GONE else View.VISIBLE
        holder.selected.setBackgroundColor(if (playing) com.impostorlabs.streamingradio.data.AppearanceTheme.current(holder.row.context).accent else PhoneUi.CANVAS)
        StationFavoritePresentation
            .from(station.channelId in prefs.starredIds)
            .render(holder.heart, station.title)
        holder.heart.setOnClickListener { prefs.toggleStar(station.channelId) }
        holder.row.setOnClickListener {
            explicitSelectionVersion++
            explicitStationId = station.channelId
            play(station)
        }
        val uri = metadata.phoneStationArtworkUri(holder.row.context, prefs, station)
        val fallback = R.drawable.station_artwork_fallback
        val artworkKey = "${uri?.toString() ?: "resource"}:$fallback:${station.title}"
        val preferenceKey = artworkPreferenceKey(station)
        // State-only updates keep an attached row's existing drawable until re-entry.
        // Artwork refresh payloads and explicit artwork preferences update immediately.
        if (holder.artworkStationId != station.channelId ||
            holder.artworkPreferenceKey != preferenceKey ||
            refreshArtwork ||
            (!holder.artworkAttached && holder.artworkKey != artworkKey)
        ) {
            holder.artworkStationId = station.channelId
            holder.artworkKey = artworkKey
            holder.artworkPreferenceKey = preferenceKey
            holder.initials.visibility = View.GONE
            holder.logo.visibility = View.VISIBLE
            if (uri == null && fallback != R.drawable.station_artwork_fallback) {
                CrossfadeArtworkDrawable.cancelOn(holder.logo)
                holder.logo.setImageResource(fallback)
            } else {
                val nextDrawable = artworkCache.drawable(uri, station.title)
                val currentDrawable = CrossfadeArtworkDrawable.unwrap(holder.logo.drawable)
                val sameBitmap = currentDrawable is android.graphics.drawable.BitmapDrawable &&
                    nextDrawable is android.graphics.drawable.BitmapDrawable &&
                    currentDrawable.bitmap === nextDrawable.bitmap
                val sameInitials = currentDrawable is PhoneStationArtwork &&
                    nextDrawable is PhoneStationArtwork &&
                    currentDrawable.toString() == nextDrawable.toString()
                if (!sameBitmap && !sameInitials) {
                    val shouldCrossfade = refreshArtwork &&
                        holder.artworkAttached &&
                        prefs.artworkTransitionsEnabled &&
                        currentDrawable != null
                    if (shouldCrossfade) {
                        CrossfadeArtworkDrawable.transition(
                            holder.logo,
                            nextDrawable,
                            CrossfadeArtworkDrawable.ROW_DURATION_MS
                        )
                    } else {
                        CrossfadeArtworkDrawable.cancelOn(holder.logo)
                        holder.logo.setImageDrawable(nextDrawable)
                    }
                }
            }
        }
    }

    override fun onViewAttachedToWindow(holder: Holder) {
        super.onViewAttachedToWindow(holder)
        holder.artworkAttached = false
        val position = holder.bindingAdapterPosition
        if (position in stations.indices) {
            bind(holder, position, refreshArtwork = true)
        }
        holder.artworkAttached = true
    }

    override fun onViewDetachedFromWindow(holder: Holder) {
        holder.artworkAttached = false
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: Holder) {
        CrossfadeArtworkDrawable.cancelOn(holder.logo)
        holder.initials.visibility = View.GONE
        holder.logo.setImageDrawable(null)
        holder.artworkStationId = null
        holder.artworkKey = null
        holder.artworkPreferenceKey = null
        holder.artworkAttached = false
        holder.row.isSelected = false
        ViewCompat.setStateDescription(holder.row, null)
        super.onViewRecycled(holder)
    }

    class Holder(root: View, val row: View, val selected: View, val title: TextView, val subtitle: TextView,
        val initials: TextView, val logo: ImageView, val heart: ImageButton) : RecyclerView.ViewHolder(root) {
        var artworkStationId: String? = null
        var artworkKey: String? = null
        var artworkPreferenceKey: String? = null
        var artworkAttached = false
    }

    private companion object { const val PREFETCH_ROWS = 32 }
}

/** Reveal a station once per selection, without snapping back on metadata or artwork updates. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PhoneStationFollow {
    private var selection: Pair<String, String>? = null
    private var followingSelection = false
    private var userScrolled = false
    private var activeAdapter: PhoneStationAdapter? = null
    private var motion: ValueAnimator? = null
    private var observedList: RecyclerView? = null
    private var focusObserver: ViewTreeObserver? = null
    private var handledSelection: Pair<PhoneStationAdapter, Long>? = null
    private var allowedInputFocus: View? = null
    private var allowedAccessibilityFocus: View? = null
    private var adjustingScroll = false

    private fun browsing() {
        userScrolled = true
        followingSelection = false
        stop()
        cancelCentering()
    }

    private fun accessibilityFocus(view: View): View? {
        if (view.isAccessibilityFocused) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                accessibilityFocus(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun shouldYield(list: RecyclerView): Boolean {
        val input = list.findFocus()?.takeUnless { it === list }
        val accessible = accessibilityFocus(list)
        if ((input != null && input !== allowedInputFocus) ||
            (accessible != null && accessible !== allowedAccessibilityFocus)
        ) browsing()
        return userScrolled
    }

    private fun allowExplicitSelection(list: RecyclerView) {
        userScrolled = false
        // Existing focus belongs to the selection; any subsequent browsing cancels it.
        allowedInputFocus = list.findFocus()?.takeUnless { it === list }
        allowedAccessibilityFocus = accessibilityFocus(list)
    }

    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
        val list = observedList
        var ancestor = focused
        while (list != null && ancestor != null) {
            if (ancestor === list) {
                browsing()
                break
            }
            ancestor = ancestor.parent as? View
        }
    }
    private val keyListener = View.OnKeyListener { _, keyCode, event ->
        if (event.action == KeyEvent.ACTION_DOWN && keyCode in navigationKeys) browsing()
        false
    }
    private val genericMotionListener = View.OnGenericMotionListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) browsing()
        false
    }
    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) browsing()
        }

        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if ((dx != 0 || dy != 0) && !adjustingScroll && motion == null && !isCentering) {
                browsing()
            }
        }
    }

    private fun observe(list: RecyclerView, adapter: PhoneStationAdapter) {
        activeAdapter = adapter
        if (observedList === list) return
        stop()
        cancelCentering()
        observedList?.let {
            it.removeOnItemTouchListener(touchListener)
            it.removeOnLayoutChangeListener(layoutListener)
            it.removeOnScrollListener(scrollListener)
            it.setOnKeyListener(null)
            it.setOnGenericMotionListener(null)
        }
        focusObserver?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusListener)
        observedList = list
        list.addOnItemTouchListener(touchListener)
        list.addOnLayoutChangeListener(layoutListener)
        list.addOnScrollListener(scrollListener)
        list.setOnKeyListener(keyListener)
        list.setOnGenericMotionListener(genericMotionListener)
        focusObserver = list.viewTreeObserver.also {
            it.addOnGlobalFocusChangeListener(focusListener)
        }
    }

    private fun scrollBy(list: RecyclerView, distance: Float) {
        adjustingScroll = true
        try {
            list.scrollBy(0, kotlin.math.round(distance).toInt())
        } finally {
            adjustingScroll = false
        }
    }

    private fun scrollToPositionWithOffset(layout: LinearLayoutManager, position: Int, offset: Int) {
        adjustingScroll = true
        try {
            layout.scrollToPositionWithOffset(position, offset)
        } finally {
            adjustingScroll = false
        }
    }

    private fun revealImmediately(list: RecyclerView, layout: LinearLayoutManager, position: Int) {
        val distance = remainingDistance(list, layout, position)
        if (distance != 0f) scrollBy(list, distance)
        if (layout.findViewByPosition(position) == null) {
            scrollToPositionWithOffset(layout, position, list.paddingTop)
        } else {
            val remaining = remainingDistance(list, layout, position)
            if (remaining != 0f) scrollBy(list, remaining)
        }
    }

    private val touchListener = object : RecyclerView.SimpleOnItemTouchListener() {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                browsing()
            }
            return false
        }
    }
    private val layoutListener = View.OnLayoutChangeListener { view, _, top, _, bottom, _, oldTop, _, oldBottom ->
        val list = view as? RecyclerView ?: return@OnLayoutChangeListener
        if (!followingSelection || shouldYield(list) || motion != null || isCentering) return@OnLayoutChangeListener
        if (bottom - top >= oldBottom - oldTop) return@OnLayoutChangeListener
        val adapter = activeAdapter ?: return@OnLayoutChangeListener
        val stationId = selection?.second ?: return@OnLayoutChangeListener
        if (list.adapter !== adapter || !list.isShown || list.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return@OnLayoutChangeListener
        val position = adapter.positionOf(stationId)
        val layout = list.layoutManager as? LinearLayoutManager ?: return@OnLayoutChangeListener
        if (position < 0) return@OnLayoutChangeListener
        revealImmediately(list, layout, position)
    }

    fun reveal(
        list: RecyclerView,
        adapter: PhoneStationAdapter,
        collection: String,
        stationId: String?,
        scrollOnInitialSelection: Boolean = true
    ) {
        observe(list, adapter)
        val request = adapter to adapter.explicitSelectionVersion
        val explicit = adapter.explicitSelectionVersion > 0 &&
            adapter.explicitStationId == stationId && handledSelection != request
        if (explicit) {
            handledSelection = request
            stop()
            cancelCentering()
            allowExplicitSelection(list)
        }
        if (stationId == null) {
            stop()
            cancelCentering()
            selection = null
            followingSelection = false
            return
        }
        val key = collection to stationId
        val stationChanged = selection != null &&
            selection?.first == collection &&
            selection?.second != stationId &&
            list.scrollState != RecyclerView.SCROLL_STATE_DRAGGING
        if (stationChanged) {
            stop()
            cancelCentering()
            allowExplicitSelection(list)
        }
        if (shouldYield(list)) {
            selection = key
            followingSelection = false
            return
        }
        if (key == selection) {
            if (!followingSelection || shouldYield(list) || motion != null || isCentering) return
            list.doOnLayout {
                if (selection != key || !followingSelection || shouldYield(list) || motion != null || isCentering) return@doOnLayout
                if (list.adapter !== adapter || !list.isShown || list.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return@doOnLayout
                val position = adapter.positionOf(stationId)
                val layout = list.layoutManager as? LinearLayoutManager ?: return@doOnLayout
                if (position < 0) return@doOnLayout
                revealImmediately(list, layout, position)
            }
            return
        }
        stop()
        cancelCentering()
        if (adapter.positionOf(stationId) < 0) {
            selection = null
            followingSelection = false
            return
        }
        selection = key
        if (!scrollOnInitialSelection && !explicit && !stationChanged) {
            followingSelection = false
            return
        }
        followingSelection = true
        list.doOnLayout {
            if (selection != key || !followingSelection || shouldYield(list)) return@doOnLayout
            if (list.adapter !== adapter || !list.isShown) {
                selection = null
                followingSelection = false
                return@doOnLayout
            }
            if (list.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return@doOnLayout
            val position = adapter.positionOf(stationId)
            val layout = list.layoutManager as? LinearLayoutManager ?: return@doOnLayout
            if (position < 0) return@doOnLayout
            if (layout.findViewByPosition(position) == null &&
                layout.findFirstVisibleItemPosition() == RecyclerView.NO_POSITION
            ) {
                selection = null
                followingSelection = false
                return@doOnLayout
            }
            val distance = remainingDistance(list, layout, position)
            if (distance == 0f) return@doOnLayout
            if (!ValueAnimator.areAnimatorsEnabled()) {
                scrollToPositionWithOffset(layout, position, list.paddingTop)
                return@doOnLayout
            }

            list.stopScroll()
            animateTo(list, layout, adapter, key, stationId, distance)
        }
    }

    fun reset() {
        stop()
        cancelCentering()
        userScrolled = false
        followingSelection = false
        allowedInputFocus = null
        allowedAccessibilityFocus = null
        selection = null
    }

    private var centerList: RecyclerView? = null
    private var centerListener: ViewTreeObserver.OnPreDrawListener? = null
    val isCentering get() = centerListener != null

    private fun cancelCentering() {
        val observer = centerList?.viewTreeObserver
        val listener = centerListener
        if (observer?.isAlive == true && listener != null) observer.removeOnPreDrawListener(listener)
        centerList = null
        centerListener = null
    }

    /** Center the active row before allowing the list's first entry frame to draw. */
    fun centerBeforeDraw(list: RecyclerView, adapter: PhoneStationAdapter, collection: String, stationId: String?) {
        if (stationId == null) return
        observe(list, adapter)
        cancelCentering()
        val key = collection to stationId
        stop()
        allowExplicitSelection(list)
        handledSelection = adapter to adapter.explicitSelectionVersion
        selection = key
        followingSelection = true
        list.stopScroll()
        var estimated = false
        var positioned = false
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val position = adapter.positionOf(stationId)
                val layout = list.layoutManager as? LinearLayoutManager
                if (shouldYield(list) || positioned || list.adapter !== adapter || !list.isShown || position < 0 || layout == null) {
                    cancelCentering()
                    return true
                }
                val row = layout.findViewByPosition(position)
                if (row == null) {
                    if (estimated || list.height == 0) {
                        cancelCentering()
                        return true
                    }
                    layout.scrollToPositionWithOffset(position, list.height / 2 - PhoneUi.dp(list.context, 28))
                    estimated = true
                } else {
                    val rowHeight = layout.getDecoratedMeasuredHeight(row)
                    layout.scrollToPositionWithOffset(position, (list.height - rowHeight) / 2)
                    positioned = true
                }
                list.requestLayout()
                return false
            }
        }
        centerList = list
        centerListener = listener
        list.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun animateTo(
        list: RecyclerView, layout: LinearLayoutManager, adapter: PhoneStationAdapter,
        key: Pair<String, String>, stationId: String, distance: Float
    ) {
        val screens = kotlin.math.abs(distance) / list.height.coerceAtLeast(1)
        var progress = 0f
        motion = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (320 + 370 * kotlin.math.sqrt(screens)).toLong().coerceAtMost(1_650)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val position = adapter.positionOf(stationId)
                if (shouldYield(list) || list.adapter !== adapter || !list.isShown || position < 0) {
                    stop()
                    return@addUpdateListener
                }
                val next = it.animatedValue as Float
                if (progress == 1f || next == progress) return@addUpdateListener
                // Re-estimate from bound rows, then use the exact distance once the target is laid out.
                val remaining = remainingDistance(list, layout, position)
                val step = remaining * ((next - progress) / (1f - progress))
                scrollBy(list, step)
                progress = next
            }
            doOnEnd {
                motion = null
                list.post {
                    if (selection != key || shouldYield(list) ||
                        list.adapter !== adapter || !list.isShown
                    ) return@post
                    val position = adapter.positionOf(stationId)
                    if (position < 0) return@post
                    val target = layout.findViewByPosition(position)
                    if (target != null) {
                        val remaining = remainingDistance(list, layout, position)
                        if (remaining != 0f) {
                            scrollBy(list, remaining)
                        }
                    } else {
                        // Estimates are only used while the target is far offscreen;
                        // anchor it once variable-height rows are encountered.
                        scrollToPositionWithOffset(layout, position, list.paddingTop)
                    }
                }
            }
        }
        motion?.start()
    }

    private fun remainingDistance(list: RecyclerView, layout: LinearLayoutManager, position: Int): Float {
        val top = list.paddingTop
        val bottom = list.height - list.paddingBottom
        layout.findViewByPosition(position)?.let { target ->
            val targetTop = layout.getDecoratedTop(target)
            val targetBottom = layout.getDecoratedBottom(target)
            return when {
                targetTop < top || targetBottom - targetTop > bottom - top -> (targetTop - top).toFloat()
                targetBottom > bottom -> (targetBottom - bottom).toFloat()
                else -> 0f
            }
        }
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        val firstTop = layout.findViewByPosition(first)?.let(layout::getDecoratedTop) ?: return 0f
        val lastBottom = layout.findViewByPosition(last)?.let(layout::getDecoratedBottom) ?: return 0f
        val rowHeight = (lastBottom - firstTop).toFloat() / (last - first + 1)
        return if (position < first) firstTop - top - (first - position) * rowHeight
            else lastBottom - bottom + (position - last) * rowHeight
    }

    private companion object {
        val navigationKeys = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_SPACE
        )
    }

    private fun stop() {
        motion?.removeAllUpdateListeners()
        motion?.removeAllListeners()
        motion?.cancel()
        motion = null
    }
}
