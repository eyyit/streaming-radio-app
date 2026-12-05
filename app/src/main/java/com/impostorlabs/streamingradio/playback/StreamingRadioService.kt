/*
 * Copyright Impostor Labs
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

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.session.MediaSessionManager
import android.media.session.MediaSessionManager.RemoteUserInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.StreamingRadioApp
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.CatalogLimits
import com.impostorlabs.streamingradio.data.PlaybackDurationTracker
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.data.StreamBufferTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class StreamingRadioService : MediaLibraryService() {

    private var settings: AppPreferences? = null
    private var catalog: StationCatalog? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var composer: SessionMetadataComposer? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var engine: ExoPlayer? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var navigationProxy: ActiveStreamPlayerProxy? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var librarySession: MediaLibrarySession? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var recovery: StreamRecoveryCoordinator? = null

    @androidx.annotation.OptIn(UnstableApi::class)
    private var metadataCoordinator: StreamMetadataCoordinator? = null

    private var registeredPlayerListener: Player.Listener? = null
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var playlistSyncJob: Job? = null
    private var catalogObservationJob: Job? = null
    private var artworkObservationJob: Job? = null
    private var sessionStateObservationJob: Job? = null
    private var artworkBatchJob: Job? = null
    private var checkpointJob: Job? = null
    private var connectingGraceJob: Job? = null
    private var artworkRequests: Channel<Unit>? = null
    private var pausedAtElapsedMs: Long? = null
    private var lastTransportPhase: ConnectionPhase = ConnectionPhase.IDLE

    private val durationTracker = PlaybackDurationTracker(
        onAccumulated = { channelId, deltaMs ->
            settings?.addListeningTimeMs(channelId, deltaMs)
        }
    )
    private val traversal = StationTraversal()
    private var traversalParent: String? = null
    private var observedChannelId: String? = null
    private var artworkUri: String? = null
    private var appliedBufferTier: Int? = null

    @Volatile
    private var stopped = false

    private var queueRefreshQueued = false
    private var editingNeighbors = false
    private var rejoiningPhoneStream = false
    private var queueRefreshHandler: Handler? = null
    private var queueRefreshAction: Runnable? = null

    private val subscriptions =
        LinkedHashMap<MediaSession.ControllerInfo, MutableSet<String>>()
    private val visibleArtworkPages =
        LinkedHashMap<MediaSession.ControllerInfo, VisibleArtworkPage>()

    private data class VisibleArtworkPage(
        val parentId: String,
        val channelIds: List<String>
    )

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        stopped = false
        StationArtworkStore.beginServiceLaunch()

        val preferences = AppPreferences(this)
        settings = preferences
        catalog = StationCatalog.get(this)
        composer = SessionMetadataComposer(this, preferences)

        val player = buildPlayer(preferences.bufferTierIndex, Looper.getMainLooper())
        engine = player
        appliedBufferTier = preferences.bufferTierIndex
        val proxy = createNavigationProxy(player)
        navigationProxy = proxy

        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        restoreStationTraversal()

        val listener = newPlayerListener()
        registeredPlayerListener = listener
        player.addListener(listener)

        recovery = createRecoveryCoordinator(player)
        librarySession = openLibrarySession(proxy)
        recovery?.start()
        publishRecoveryState()

        coordinator().stationChanged(currentStation()?.channelId)
        refreshSessionCommands()
        publishTransport(player)

        startArtworkObservation()
        startSessionStateObservation()
        startPreferenceObservation()
        startCatalogObservation()
        restartPlaylistSynchronization()
        requestStationArtwork()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onGetSession(
        controllerInfo: MediaSession.ControllerInfo
    ): MediaLibrarySession? = if (stopped) null else librarySession

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = engine
        if (
            player == null ||
            !player.playWhenReady ||
            player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onDestroy() {
        stopped = true

        artworkRequests?.close()
        artworkRequests = null
        artworkBatchJob?.cancel()
        artworkBatchJob = null
        artworkObservationJob?.cancel()
        artworkObservationJob = null
        sessionStateObservationJob?.cancel()
        sessionStateObservationJob = null
        checkpointJob?.cancel()
        checkpointJob = null
        connectingGraceJob?.cancel()
        connectingGraceJob = null
        playlistSyncJob?.cancel()
        playlistSyncJob = null
        catalogObservationJob?.cancel()
        catalogObservationJob = null
        cancelQueuedRefresh()

        preferenceListener?.let { listener ->
            cleanup { settings?.stopObservingChanges(listener) }
        }
        preferenceListener = null

        cleanup { recovery?.stop() }
        recovery = null
        cleanup { durationTracker.stop() }
        cleanup { saveStationTraversal() }
        cleanup { metadataCoordinator?.close() }
        metadataCoordinator = null

        serviceScope.cancel()
        subscriptions.clear()
        visibleArtworkPages.clear()

        val player = engine
        registeredPlayerListener?.let { listener ->
            cleanup { player?.removeListener(listener) }
        }
        registeredPlayerListener = null

        cleanup { librarySession?.release() }
        librarySession = null
        cleanup { player?.release() }
        engine = null
        navigationProxy = null

        settings = null
        catalog = null
        composer = null
        observedChannelId = null
        artworkUri = null
        appliedBufferTier = null
        traversalParent = null
        traversal.restore(emptyTraversal())
        editingNeighbors = false
        rejoiningPhoneStream = false

        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        super.onDestroy()
    }

    private fun cleanup(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            Log.w(LOG_TAG, "Service resource cleanup failed.", failure)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun buildPlayer(tierIndex: Int, looper: Looper): ExoPlayer {
        val tier = StreamBufferTier.TIERS[tierIndex]
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                tier.floorMs,
                tier.ceilingMs,
                tier.initialPlayMs,
                tier.rebufferPlayMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(C.LENGTH_UNSET)
            .build()
        val retryPolicy = LiveStreamRetryPolicy {
            recovery?.isKnownOffline == true
        }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        return ExoPlayer.Builder(this)
            .setLooper(looper)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(RoutingMediaSourceFactory(this, retryPolicy))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                pauseAtEndOfMediaItems = shouldPauseAtEndOfMediaItems()
                shuffleModeEnabled = false
                repeatMode = Player.REPEAT_MODE_OFF
            }
    }

    private fun shouldPauseAtEndOfMediaItems(): Boolean {
        val effectiveMode = settings?.let {
            it.playMode.effective(it.mostListenedModeEnabled)
        }
        return !BuildConfig.IS_AUTOMOTIVE || effectiveMode == QueuePlayMode.SHUFFLE
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private class RoutingMediaSourceFactory(
        context: Context,
        retryPolicy: LoadErrorHandlingPolicy
    ) : MediaSource.Factory {
        private val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(StationCatalog.HTTP_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(HTTP_CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_READ_TIMEOUT_MS)
            .setKeepPostFor302Redirects(false)
        private val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        private val ordinaryFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(retryPolicy)
        private val hlsFactory = HlsMediaSource.Factory(dataSourceFactory)
            .setExtractorFactory(HlsTimedId3ExtractorFactory())
            .setLoadErrorHandlingPolicy(retryPolicy)

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val configuration = requireNotNull(mediaItem.localConfiguration) {
                "A resolved station must have a local configuration"
            }
            val contentType = Util.inferContentTypeForUriAndMimeType(
                configuration.uri,
                configuration.mimeType
            )
            return if (contentType == C.CONTENT_TYPE_HLS) {
                hlsFactory.createMediaSource(mediaItem)
            } else {
                ordinaryFactory.createMediaSource(mediaItem)
            }
        }

        override fun getSupportedTypes(): IntArray =
            (ordinaryFactory.supportedTypes.toList() + C.CONTENT_TYPE_HLS)
                .distinct()
                .toIntArray()

        override fun setDrmSessionManagerProvider(
            drmSessionManagerProvider: DrmSessionManagerProvider
        ): MediaSource.Factory {
            ordinaryFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            hlsFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(
            loadErrorHandlingPolicy: LoadErrorHandlingPolicy
        ): MediaSource.Factory {
            ordinaryFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            return this
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun createNavigationProxy(player: ExoPlayer): ActiveStreamPlayerProxy =
        ActiveStreamPlayerProxy(player).apply {
            stationNavigation = { delta ->
                navigateStationOrder(delta)
                true
            }
            onSeekNext = {
                navigateStationOrder(1)
                true
            }
            onSeekPrevious = {
                navigateStationOrder(-1)
                true
            }
            onExplicitStationSelect = { item -> adoptInitialCollection(item) }
            canNavigate = {
                !stopped && libraryDependenciesAvailable() &&
                    navigationMembers().size > 1
            }
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun openLibrarySession(
        proxy: ActiveStreamPlayerProxy
    ): MediaLibrarySession {
        val builder = MediaLibrarySession.Builder(this, proxy, newLibraryCallback())
            .setCustomLayout(transportButtons())

        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(packageName)
        val activityInfo = packageManager.queryIntentActivities(launcherIntent, 0)
            .firstOrNull()
            ?.activityInfo

        if (activityInfo != null) {
            val explicitIntent = Intent(launcherIntent)
                .setComponent(ComponentName(activityInfo.packageName, activityInfo.name))
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            builder.setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    explicitIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
        return builder.build()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun createRecoveryCoordinator(player: ExoPlayer): StreamRecoveryCoordinator =
        StreamRecoveryCoordinator(this, player) { phase ->
            if (!stopped) {
                publishRecoveryPhase(phase)
                coordinatorIfAvailable()?.render()
            }
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun publishRecoveryState() {
        recovery?.let { publishRecoveryPhase(it.status) }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun publishRecoveryPhase(phase: StreamRecoveryCoordinator.RecoveryPhase) {
        LivePlaybackHub.dispatch(
            PlaybackSignal.RecoveryUpdated(
                recovering = phase == StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF,
                offline = phase == StreamRecoveryCoordinator.RecoveryPhase.NO_INTERNET,
                permanentFailure =
                    phase == StreamRecoveryCoordinator.RecoveryPhase.FAILED_PERMANENT
            )
        )
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun libraryDependenciesAvailable(): Boolean =
        settings != null && catalog != null && composer != null

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolver(): BrowseTreeResolver =
        BrowseTreeResolver(
            this,
            checkNotNull(catalog) { "Station catalog is not bound" },
            checkNotNull(settings) { "Preferences are not bound" },
            checkNotNull(composer) { "Metadata composer is not bound" },
            BuildConfig.IS_AUTOMOTIVE
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun coordinator(): StreamMetadataCoordinator {
        check(!stopped) { "The service has stopped" }
        metadataCoordinator?.let { return it }
        val preferences = checkNotNull(settings) { "Preferences are not bound" }
        checkNotNull(engine) { "Player is not bound" }
        checkNotNull(catalog) { "Station catalog is not bound" }
        checkNotNull(composer) { "Metadata composer is not bound" }

        return StreamMetadataCoordinator(
            context = this,
            prefs = preferences,
            scope = serviceScope,
            engine = { checkNotNull(engine) { "Player is not bound" } },
            activeChannel = { currentStation() },
            composer = { checkNotNull(composer) { "Metadata composer is not bound" } },
            collectionLabel = {
                val tree = resolver()
                tree.label(tree.activeParent())
            },
            hideTrackArtwork = { false },
            readArtworkUri = { artworkUri },
            writeArtworkUri = { artworkUri = it }
        ).also { metadataCoordinator = it }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun coordinatorIfAvailable(): StreamMetadataCoordinator? =
        if (!stopped && engine != null && libraryDependenciesAvailable()) {
            coordinator()
        } else {
            null
        }

    private fun validStation(station: RadioStation?): RadioStation? =
        station?.takeIf {
            it.channelId.isNotBlank() && it.channelId.length <= CatalogLimits.MAX_ID
        }

    private fun stationForMediaId(mediaId: String?): RadioStation? {
        if (mediaId == null) return null
        return validStation(catalog?.findByMediaId(mediaId))
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun currentStation(): RadioStation? =
        stationForMediaId(engine?.currentMediaItem?.mediaId)

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun requestedStation(item: MediaItem): RadioStation? =
        stationForMediaId(resolver().canonicalParent(item.mediaId))

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun navigationMembers(): List<RadioStation> {
        if (!libraryDependenciesAvailable()) return emptyList()
        val tree = resolver()
        val members = tree.members(tree.activeParent())
        val selected = currentStation() ?: return members
        return CollectionQueue.withSelected(members, selected) { it.channelId }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun isShuffleMode(): Boolean {
        val preferences = settings ?: return false
        return preferences.playMode
            .effective(preferences.mostListenedModeEnabled)
            .storageKey == "shuffle"
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun adoptInitialCollection(item: MediaItem) {
        if (stopped || !libraryDependenciesAvailable()) return
        val preferences = settings ?: return
        if (preferences.activeBrowseParent.isNotBlank()) return
        val scope = RadioStation.extractScopeParent(item.mediaId) ?: return
        val tree = resolver()
        val parent = tree.canonicalParent(scope)
        if (parent == ROUTE_CURRENT || !tree.isCollection(parent)) return
        preferences.activeBrowseParent = parent
        alignTraversal(parent)
        requestStationArtwork()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun activateCollection(rawParent: String): String {
        val preferences = checkNotNull(settings)
        val tree = resolver()
        val canonical = tree.canonicalParent(rawParent)
        val resolved = if (canonical == ROUTE_CURRENT) tree.activeParent() else canonical
        val parent = if (tree.isCollection(resolved) && resolved != ROUTE_CURRENT) {
            resolved
        } else {
            ROUTE_CATALOG
        }

        if (preferences.activeBrowseParent != parent) {
            preferences.activeBrowseParent = parent
        }
        alignTraversal(parent)
        requestStationArtwork()
        return parent
    }

    private fun emptyTraversal(): StationTraversal.Snapshot =
        StationTraversal.Snapshot(
            history = emptyList(),
            cursor = -1,
            remaining = emptyList(),
            pool = emptyList()
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun alignTraversal(parent: String) {
        if (traversalParent == parent) return
        traversalParent = parent
        traversal.restore(emptyTraversal())
        currentStation()?.let { traversal.observe(it.channelId) }
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun navigateStationOrder(delta: Int): Boolean {
        if (stopped || (delta != -1 && delta != 1)) return false
        val player = engine ?: return false
        if (!libraryDependenciesAvailable()) return false

        val tree = resolver()
        val parent = tree.activeParent()
        alignTraversal(parent)
        val members = navigationMembers()
        if (members.isEmpty()) return false

        val ids = members.map { it.channelId }
        val current = currentStation()?.channelId
        val target = if (isShuffleMode()) {
            if (delta > 0) {
                traversal.next(ids, current)
            } else {
                traversal.previous(ids.toSet(), current)
            }
        } else {
            orderedNeighbor(ids, current, delta)
        } ?: return false

        if (target == current) {
            saveStationTraversal()
            return true
        }

        val targetStation = members.firstOrNull { it.channelId == target } ?: return false
        val requestedPlayback = if (BuildConfig.IS_AUTOMOTIVE) true else player.playWhenReady
        val loadedIndex = (0 until player.mediaItemCount).firstOrNull { index ->
            RadioStation.parseChannelId(player.getMediaItemAt(index).mediaId) == target
        }

        if (loadedIndex != null) {
            player.seekToDefaultPosition(loadedIndex)
        } else {
            player.setMediaItem(tree.stationItem(targetStation, parent))
        }
        player.prepare()
        if (player.playWhenReady != requestedPlayback) {
            player.playWhenReady = requestedPlayback
        }

        traversal.observe(target)
        saveStationTraversal()
        scheduleQueueRefresh()
        return true
    }

    private fun orderedNeighbor(
        ids: List<String>,
        current: String?,
        delta: Int
    ): String? {
        if (ids.isEmpty()) return null
        val index = ids.indexOf(current)
        if (index < 0) return if (delta > 0) ids.first() else ids.last()
        val targetIndex = if (delta > 0) {
            if (index == ids.lastIndex) 0 else index + 1
        } else {
            if (index == 0) ids.lastIndex else index - 1
        }
        return ids[targetIndex]
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun refreshQueueAroundCurrent() {
        if (stopped || editingNeighbors || !libraryDependenciesAvailable()) return
        val player = engine ?: return
        val currentItem = player.currentMediaItem ?: return

        editingNeighbors = true
        try {
            val selected = stationForMediaId(currentItem.mediaId)
            if (selected == null) {
                player.stop()
                player.clearMediaItems()
                observedChannelId = null
                stopDurationTracking(false)
                coordinatorIfAvailable()?.stationChanged(null)
                requestStationArtwork()
                saveStationTraversal()
                return
            }

            val tree = resolver()
            val parent = tree.activeParent()
            alignTraversal(parent)
            val members = CollectionQueue.withSelected(
                tree.members(parent),
                selected
            ) { it.channelId }
            val ids = members.map { it.channelId }

            val previousId: String?
            val nextId: String?
            if (ids.size <= 1) {
                previousId = null
                nextId = null
            } else if (isShuffleMode()) {
                previousId = traversal.peekPrevious(ids.toSet(), selected.channelId)
                    ?.takeUnless { it == selected.channelId }
                nextId = traversal.peekNext(ids, selected.channelId)
                    ?.takeUnless { it == selected.channelId }
            } else {
                previousId = orderedNeighbor(ids, selected.channelId, -1)
                nextId = orderedNeighbor(ids, selected.channelId, 1)
            }

            val previousStation = members.firstOrNull { it.channelId == previousId }
            val nextStation = members.firstOrNull { it.channelId == nextId }

            reconcilePreviousNeighbor(player, previousStation, parent, tree)
            reconcileNextNeighbor(player, nextStation, parent, tree)
            saveStationTraversal()
        } finally {
            editingNeighbors = false
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun reconcilePreviousNeighbor(
        player: ExoPlayer,
        previous: RadioStation?,
        parent: String,
        tree: BrowseTreeResolver
    ) {
        val index = player.currentMediaItemIndex
        if (index == C.INDEX_UNSET) return

        val unchanged = if (previous == null) {
            index == 0
        } else {
            index == 1 &&
                RadioStation.parseChannelId(player.getMediaItemAt(0).mediaId) ==
                previous.channelId
        }
        if (unchanged) return

        if (index > 0) player.removeMediaItems(0, index)
        if (previous != null) {
            player.addMediaItem(0, tree.stationItem(previous, parent))
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun reconcileNextNeighbor(
        player: ExoPlayer,
        next: RadioStation?,
        parent: String,
        tree: BrowseTreeResolver
    ) {
        val index = player.currentMediaItemIndex
        if (index == C.INDEX_UNSET) return
        val firstFollowing = index + 1
        val followingCount = player.mediaItemCount - firstFollowing

        val unchanged = if (next == null) {
            followingCount == 0
        } else {
            followingCount == 1 &&
                RadioStation.parseChannelId(player.getMediaItemAt(firstFollowing).mediaId) ==
                next.channelId
        }
        if (unchanged) return

        if (followingCount > 0) {
            player.removeMediaItems(firstFollowing, player.mediaItemCount)
        }
        if (next != null) {
            player.addMediaItem(firstFollowing, tree.stationItem(next, parent))
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun scheduleQueueRefresh() {
        if (stopped || queueRefreshQueued) return
        val player = engine ?: return
        val handler = Handler(player.applicationLooper)
        val action = Runnable {
            queueRefreshQueued = false
            queueRefreshHandler = null
            queueRefreshAction = null
            if (!stopped) {
                refreshQueueAroundCurrent()
                coordinatorIfAvailable()?.render()
                refreshSessionCommands()
                publishBrowseChanges()
            }
        }

        queueRefreshQueued = true
        queueRefreshHandler = handler
        queueRefreshAction = action
        if (!handler.post(action)) {
            queueRefreshQueued = false
            queueRefreshHandler = null
            queueRefreshAction = null
        }
    }

    private fun cancelQueuedRefresh() {
        queueRefreshAction?.let { queueRefreshHandler?.removeCallbacks(it) }
        queueRefreshAction = null
        queueRefreshHandler = null
        queueRefreshQueued = false
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun saveStationTraversal() {
        if (!libraryDependenciesAvailable()) return
        val parent = resolver().activeParent()
        alignTraversal(parent)
        val snapshot = traversal.snapshot()
        val encoded = JSONObject()
            .put("parent", parent)
            .put("history", JSONArray(snapshot.history))
            .put("cursor", snapshot.cursor)
            .put("remaining", JSONArray(snapshot.remaining))
            .put("pool", JSONArray(snapshot.pool))
            .toString()

        val preferences = getSharedPreferences(NAVIGATION_PREFERENCES, Context.MODE_PRIVATE)
        val previous = try {
            preferences.getString(NAVIGATION_STATE, null)
        } catch (_: ClassCastException) {
            null
        }
        if (previous != encoded) {
            preferences.edit().putString(NAVIGATION_STATE, encoded).apply()
        }
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun restoreStationTraversal() {
        if (!libraryDependenciesAvailable()) return
        val parent = resolver().activeParent()
        traversalParent = parent
        traversal.restore(emptyTraversal())

        try {
            val stored = getSharedPreferences(NAVIGATION_PREFERENCES, Context.MODE_PRIVATE)
                .getString(NAVIGATION_STATE, null)
                ?: return
            if (stored.length > CatalogLimits.MAX_BYTES) return

            val objectState = JSONObject(stored)
            if (objectState.opt("parent") != parent) return
            val snapshot = StationTraversal.Snapshot(
                history = restoredIds(objectState.optJSONArray("history"), 512),
                cursor = objectState.opt("cursor") as? Int ?: -1,
                remaining = restoredIds(
                    objectState.optJSONArray("remaining"),
                    CatalogLimits.MAX_CATALOG_STATIONS
                ),
                pool = restoredIds(
                    objectState.optJSONArray("pool"),
                    CatalogLimits.MAX_CATALOG_STATIONS
                )
            )
            traversal.restore(snapshot)
        } catch (_: Exception) {
            traversal.restore(emptyTraversal())
        }
    }

    private fun restoredIds(array: JSONArray?, maximumSize: Int): List<String> {
        if (array == null || array.length() > maximumSize) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val id = array.opt(index) as? String ?: continue
            if (id.isNotBlank() && id.length <= CatalogLimits.MAX_ID) {
                result.add(id)
            }
        }
        return result
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun newPlayerListener(): Player.Listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (stopped) return
            observeSelection(mediaItem)
        }

        override fun onMetadata(metadata: Metadata) {
            if (!stopped) coordinatorIfAvailable()?.accept(metadata)
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!stopped) coordinatorIfAvailable()?.tracksChanged(tracks)
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (stopped || player !== engine) return
            publishTransport(player)
            updateDurationAccounting()
            coordinatorIfAvailable()?.render()

            if (
                recovery == null &&
                !BuildConfig.IS_AUTOMOTIVE &&
                player.playbackState == Player.STATE_ENDED &&
                player.playWhenReady
            ) {
                rejoinCurrentPhoneStream()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (stopped) return
            updateDurationAccounting()
            engine?.let { publishTransport(it) }
        }

        override fun onVolumeChanged(volume: Float) {
            if (!stopped) updateDurationAccounting()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (stopped) return
            updateDurationAccounting()
            engine?.let { publishTransport(it) }
            coordinatorIfAvailable()?.render()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (stopped) return
            if (!playWhenReady) {
                pausedAtElapsedMs = SystemClock.elapsedRealtime()
            } else {
                val pausedAt = pausedAtElapsedMs
                pausedAtElapsedMs = null
                val player = engine
                if (
                    pausedAt != null &&
                    SystemClock.elapsedRealtime() - pausedAt >= STALE_RESUME_MS &&
                    player != null &&
                    player.currentMediaItem != null &&
                    player.playbackState == Player.STATE_READY &&
                    !rejoiningPhoneStream
                ) {
                    player.stop()
                    player.seekToDefaultPosition(player.currentMediaItemIndex)
                    player.prepare()
                }
            }
            if (
                recovery == null &&
                !BuildConfig.IS_AUTOMOTIVE &&
                !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            ) {
                rejoinCurrentPhoneStream()
            } else {
                updateDurationAccounting()
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun observeSelection(item: MediaItem?) {
        updateDurationAccounting()
        val station = stationForMediaId(item?.mediaId)
        val channelId = station?.channelId
        if (channelId == observedChannelId) return

        observedChannelId = channelId
        coordinatorIfAvailable()?.stationChanged(channelId)
        requestStationArtwork()

        if (station != null && libraryDependenciesAvailable()) {
            alignTraversal(resolver().activeParent())
            traversal.observe(station.channelId)
            settings?.recordVisit(station.channelId)
            saveStationTraversal()
        }
        scheduleQueueRefresh()
        refreshSessionCommands()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun rejoinCurrentPhoneStream() {
        // An attached coordinator owns EOF, connectivity and pause authorization.
        // Keep this fallback only for service bindings without a coordinator.
        if (recovery != null || stopped || BuildConfig.IS_AUTOMOTIVE || rejoiningPhoneStream) return
        val player = engine ?: return
        if (player.currentMediaItem == null || currentStation() == null) return

        rejoiningPhoneStream = true
        try {
            player.seekToDefaultPosition(player.currentMediaItemIndex)
            player.prepare()
            player.playWhenReady = true
        } finally {
            rejoiningPhoneStream = false
        }
    }

    private fun publishTransport(player: Player) {
        if (stopped) return
        val rawPhase = when {
            player.playerError != null -> ConnectionPhase.ERROR
            player.playbackState == Player.STATE_BUFFERING -> ConnectionPhase.CONNECTING
            player.playbackState == Player.STATE_READY -> ConnectionPhase.LIVE
            else -> ConnectionPhase.IDLE
        }
        val phase = if (rawPhase == ConnectionPhase.CONNECTING && lastTransportPhase == ConnectionPhase.LIVE && player.playWhenReady) {
            armConnectingGrace(player)
            ConnectionPhase.LIVE
        } else {
            connectingGraceJob?.cancel()
            connectingGraceJob = null
            lastTransportPhase = rawPhase
            rawPhase
        }
        LivePlaybackHub.dispatch(
            PlaybackSignal.TransportUpdated(
                requested = player.playWhenReady,
                audible = player.isPlaying,
                phase = phase
            )
        )
    }

    private fun armConnectingGrace(player: Player) {
        if (connectingGraceJob?.isActive == true) return
        val tier = StreamBufferTier.TIERS[
            (settings?.bufferTierIndex ?: StreamBufferTier.DEFAULT_TIER)
                .coerceIn(StreamBufferTier.TIERS.indices)
        ]
        val graceMs = tier.initialPlayMs.toLong() + CONNECTING_GRACE_EXTRA_MS
        connectingGraceJob = serviceScope.launch {
            delay(graceMs)
            if (stopped || engine !== player) return@launch
            if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                lastTransportPhase = ConnectionPhase.CONNECTING
                LivePlaybackHub.dispatch(
                    PlaybackSignal.TransportUpdated(
                        requested = player.playWhenReady,
                        audible = player.isPlaying,
                        phase = ConnectionPhase.CONNECTING
                    )
                )
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun audibleChannelId(): String? {
        if (stopped) return null
        val player = engine ?: return null
        if (!player.isPlaying || !(player.volume > 0f)) return null
        return currentStation()?.channelId
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun updateDurationAccounting() {
        val audibleId = audibleChannelId()
        if (audibleId == null) {
            stopDurationTracking(true)
            return
        }

        durationTracker.update(audibleId)
        if (checkpointJob?.isActive == true) return

        checkpointJob = serviceScope.launch {
            val runningJob = currentCoroutineContext()[Job]
            try {
                while (isActive) {
                    delay(LISTENING_CHECKPOINT_MS)
                    currentCoroutineContext().ensureActive()
                    val currentAudibleId = audibleChannelId()
                    if (currentAudibleId == null) {
                        durationTracker.stop()
                        saveStationTraversal()
                        break
                    }
                    durationTracker.update(currentAudibleId)
                    currentCoroutineContext().ensureActive()
                    durationTracker.checkpoint()
                    saveStationTraversal()
                }
            } finally {
                if (checkpointJob === runningJob) {
                    checkpointJob = null
                }
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun stopDurationTracking(saveTraversal: Boolean) {
        checkpointJob?.cancel()
        checkpointJob = null
        durationTracker.stop()
        if (saveTraversal) saveStationTraversal()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startPreferenceObservation() {
        val preferences = settings ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!stopped) {
                val player = engine
                if (player != null) {
                    Handler(player.applicationLooper).post {
                        if (!stopped) handlePreferenceChange(key)
                    }
                }
            }
        }
        preferenceListener = listener
        preferences.observeChanges(listener)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun handlePreferenceChange(key: String?) {
        if (stopped) return
        try {
            when (key) {
                AppPreferences.KEY_REMOTE_PLAYLISTS -> restartPlaylistSynchronization()
                AppPreferences.KEY_BUFFER_TIER, null -> replacePlayerForBufferTier()
                AppPreferences.KEY_ONLINE_ARTWORK -> {
                    coordinatorIfAvailable()?.artworkPreferenceChanged()
                    requestStationArtwork()
                }
                AppPreferences.KEY_ACTIVE_BROWSE -> requestStationArtwork()
                AppPreferences.KEY_SHOW_RELEASE_YEAR ->
                    coordinatorIfAvailable()?.render(force = true)
                AppPreferences.KEY_PLAY_MODE,
                AppPreferences.KEY_MOST_LISTENED_ENABLED -> {
                    traversal.invalidateOrder()
                    engine?.shuffleModeEnabled = false
                    engine?.pauseAtEndOfMediaItems = shouldPauseAtEndOfMediaItems()
                    coordinatorIfAvailable()?.render(force = true)
                }
            }
            if (key?.startsWith("custom_art_") == true || key == "station_artwork_revision") {
                coordinatorIfAvailable()?.artworkPreferenceChanged()
            }
        } finally {
            scheduleQueueRefresh()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startSessionStateObservation() {
        sessionStateObservationJob?.cancel()
        sessionStateObservationJob = serviceScope.launch {
            LivePlaybackHub.session
                .map { it.isArtworkPending() }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (!stopped) refreshSessionCommands()
                }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startCatalogObservation() {
        val stationCatalog = catalog ?: return
        catalogObservationJob?.cancel()
        catalogObservationJob = serviceScope.launch {
            stationCatalog.revisions.collect {
                if (!stopped) {
                    scheduleQueueRefresh()
                    requestStationArtwork()
                }
            }
        }
    }

    private fun restartPlaylistSynchronization() {
        if (stopped) return
        val stationCatalog = catalog ?: return
        playlistSyncJob?.cancel()
        playlistSyncJob = serviceScope.launch {
            while (isActive && !stopped) {
                try {
                    stationCatalog.syncRemotePlaylists()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(LOG_TAG, "Playlist synchronization failed; retaining cached stations.", failure)
                }
                delay(PERIODIC_PLAYLIST_SYNC_MS)
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun replacePlayerForBufferTier() {
        if (stopped) return
        val oldPlayer = engine ?: return
        val preferences = settings ?: return
        val nextTier = preferences.bufferTierIndex
        if (appliedBufferTier == nextTier) return

        val oldProxy = navigationProxy ?: createNavigationProxy(oldPlayer)
        val oldListener = registeredPlayerListener
        val oldRecovery = recovery
        val items = loadedItems(oldPlayer)
        val index = oldPlayer.currentMediaItemIndex
            .takeIf { it in items.indices } ?: 0
        val position = if (oldPlayer.isCurrentMediaItemLive) {
            C.TIME_UNSET
        } else {
            oldPlayer.currentPosition
        }
        val requestedPlayback = oldPlayer.playWhenReady
        val shouldPrepare = items.isNotEmpty() &&
            (
                oldPlayer.playbackState == Player.STATE_READY ||
                    oldPlayer.playbackState == Player.STATE_BUFFERING ||
                    requestedPlayback
                )

        val replacement = buildPlayer(nextTier, oldPlayer.applicationLooper)
        var adopted = false
        var originalFailure: Throwable? = null
        try {
            replacement.volume = oldPlayer.volume
            replacement.playbackParameters = oldPlayer.playbackParameters
            replacement.trackSelectionParameters = oldPlayer.trackSelectionParameters
            replacement.playlistMetadata = oldPlayer.playlistMetadata
            if (items.isNotEmpty()) {
                replacement.setMediaItems(items, index, position)
            }

            val replacementProxy = createNavigationProxy(replacement)
            stopDurationTracking(true)
            oldRecovery?.stop()
            oldListener?.let { oldPlayer.removeListener(it) }

            engine = replacement
            navigationProxy = replacementProxy
            recovery = null

            try {
                librarySession?.setPlayer(replacementProxy)
            } catch (failure: RuntimeException) {
                engine = oldPlayer
                navigationProxy = oldProxy
                recovery = oldRecovery

                attemptRollback(failure) { librarySession?.setPlayer(oldProxy) }
                attemptRollback(failure) {
                    oldListener?.let { oldPlayer.addListener(it) }
                }
                attemptRollback(failure) { oldRecovery?.start() }
                attemptRollback(failure) {
                    publishRecoveryState()
                    publishTransport(oldPlayer)
                    updateDurationAccounting()
                }
                throw failure
            }

            adopted = true
            oldPlayer.release()
            appliedBufferTier = nextTier

            val listener = newPlayerListener()
            registeredPlayerListener = listener
            replacement.addListener(listener)
            recovery = createRecoveryCoordinator(replacement)
            recovery?.start()

            if (shouldPrepare) replacement.prepare()
            replacement.playWhenReady = requestedPlayback

            publishRecoveryState()
            publishTransport(replacement)
            updateDurationAccounting()
            coordinatorIfAvailable()?.tracksChanged(replacement.currentTracks)
            coordinatorIfAvailable()?.render(force = true)
            refreshSessionCommands()
            scheduleQueueRefresh()
        } catch (failure: Throwable) {
            originalFailure = failure
            throw failure
        } finally {
            if (!adopted) {
                try {
                    replacement.release()
                } catch (releaseFailure: RuntimeException) {
                    val failure = originalFailure
                    if (failure != null) {
                        failure.addSuppressed(releaseFailure)
                    } else {
                        throw releaseFailure
                    }
                }
            }
        }
    }

    private fun attemptRollback(failure: RuntimeException, action: () -> Unit) {
        try {
            action()
        } catch (rollbackFailure: RuntimeException) {
            if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
        }
    }

    private fun loadedItems(player: Player): List<MediaItem> =
        List(player.mediaItemCount) { player.getMediaItemAt(it) }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun startArtworkObservation() {
        if (artworkRequests != null) return
        val requests = Channel<Unit>(Channel.CONFLATED)
        artworkRequests = requests
        artworkObservationJob = serviceScope.launch {
            var runningCandidateIds: Set<String> = emptySet()
            var hasRunOnce = false
            for (request in requests) {
                if (hasRunOnce) {
                    // Let station-switch cube transitions settle before starting/restarting preload.
                    delay(450L)
                }
                if (stopped || settings?.onlineArtworkEnabled != true) {
                    artworkBatchJob?.cancelAndJoin()
                    artworkBatchJob = null
                    runningCandidateIds = emptySet()
                    continue
                }

                val candidates = artworkCandidates()
                if (candidates.isEmpty()) {
                    artworkBatchJob?.cancelAndJoin()
                    artworkBatchJob = null
                    runningCandidateIds = emptySet()
                    continue
                }
                val candidateIds = candidates.mapTo(linkedSetOf()) { it.channelId }
                // Keep an already-running preload batch alive when all requested stations are
                // already included, so station changes do not abort ongoing logo discovery.
                if (artworkBatchJob?.isActive == true && candidateIds.all { it in runningCandidateIds }) {
                    continue
                }
                artworkBatchJob?.cancelAndJoin()
                artworkBatchJob = null
                runningCandidateIds = candidateIds
                hasRunOnce = true
                artworkBatchJob = launch {
                    try {
                        StationArtworkStore.preload(
                            context = this@StreamingRadioService,
                            stations = candidates,
                            pruneUnused = false
                        ) { station ->
                            currentCoroutineContext().ensureActive()
                            val player = engine
                            if (!stopped && player != null) {
                                withContext(
                                    Handler(player.applicationLooper).asCoroutineDispatcher()
                                ) {
                                    currentCoroutineContext().ensureActive()
                                    if (
                                        !stopped &&
                                        catalog?.findById(station.channelId) != null
                                    ) {
                                        coordinatorIfAvailable()?.render(force = true)
                                        publishBrowseChanges()
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(LOG_TAG, "Station artwork preparation failed.", failure)
                    } finally {
                        if (runningCandidateIds === candidateIds) {
                            runningCandidateIds = emptySet()
                        }
                    }
                }
            }
        }
    }

    private fun requestStationArtwork() {
        if (!stopped) artworkRequests?.trySend(Unit)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun artworkCandidates(): List<RadioStation> {
        if (!libraryDependenciesAvailable()) return emptyList()
        val stationCatalog = catalog ?: return emptyList()
        val candidates = LinkedHashMap<String, RadioStation>()

        fun add(station: RadioStation?) {
            if (station != null && candidates.size < ARTWORK_BATCH_SIZE) {
                candidates.putIfAbsent(station.channelId, station)
            }
        }

        add(currentStation())
        for (page in visibleArtworkPages.values.toList().asReversed()) {
            for (channelId in page.channelIds) {
                add(validStation(stationCatalog.findById(channelId)))
                if (candidates.size == ARTWORK_BATCH_SIZE) return candidates.values.toList()
            }
        }
        val tree = resolver()
        for (station in tree.members(tree.activeParent())) {
            add(station)
            if (candidates.size == ARTWORK_BATCH_SIZE) break
        }
        if (candidates.size < ARTWORK_BATCH_SIZE) {
            for (station in stationCatalog.all()) {
                add(station)
                if (candidates.size == ARTWORK_BATCH_SIZE) break
            }
        }
        return candidates.values.toList()
    }

    private fun rememberArtworkPage(
        browser: MediaSession.ControllerInfo,
        parentId: String,
        items: List<MediaItem>
    ) {
        val ids = LinkedHashSet<String>()
        for (item in items) {
            stationForMediaId(item.mediaId)?.let { ids.add(it.channelId) }
            if (ids.size == ARTWORK_BATCH_SIZE) break
        }

        if (ids.isEmpty()) {
            if (visibleArtworkPages.remove(browser) != null) requestStationArtwork()
            return
        }

        val page = VisibleArtworkPage(parentId, ids.toList())
        if (visibleArtworkPages[browser] == page) return
        visibleArtworkPages.remove(browser)
        visibleArtworkPages[browser] = page
        requestStationArtwork()
    }

    private fun forgetArtworkPage(
        browser: MediaSession.ControllerInfo,
        parentId: String?
    ) {
        val existing = visibleArtworkPages[browser] ?: return
        if (parentId == null || existing.parentId == parentId) {
            visibleArtworkPages.remove(browser)
            requestStationArtwork()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun controllerAccess(
        controller: MediaSession.ControllerInfo
    ): MediaControllerAccessPolicy.Access =
        MediaControllerAccessPolicy.access(
            uid = controller.uid,
            packageName = controller.packageName,
            appUid = applicationInfo.uid,
            appPackageName = packageName,
            trusted = controller.isTrusted || verifiedLegacyMediaTrust(controller),
            diagnosticsEnabled = false
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun verifiedLegacyMediaTrust(
        controller: MediaSession.ControllerInfo
    ): Boolean {
        if (
            controller.controllerVersion !=
            MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
        ) {
            return false
        }

        val isSystemMediaSentinel =
            controller.packageName == LEGACY_CONTROLLER_PACKAGE ||
                controller.packageName == Intent.ACTION_MEDIA_BUTTON

        if (controller.uid < 0) {
            // Media3's MediaSessionService / MediaButtonReceiver and AAOS CarInputService
            // can construct a legacy media-button controller with UNKNOWN_UID (-1).
            return BuildConfig.IS_AUTOMOTIVE && isSystemMediaSentinel
        }

        val isSystemUid =
            controller.uid == android.os.Process.SYSTEM_UID ||
                controller.uid % 100_000 == android.os.Process.SYSTEM_UID

        return try {
            if (
                isSystemUid &&
                (isSystemMediaSentinel ||
                    controller.packageName == "android" ||
                    controller.packageName == "com.android.car")
            ) {
                return true
            }
            val packages = packageManager.getPackagesForUid(controller.uid)
            val packageMatchesUid = packages?.contains(controller.packageName) == true
            val crossUserHidden = BuildConfig.IS_AUTOMOTIVE && packages == null
            if (!packageMatchesUid && !crossUserHidden) {
                false
            } else if (
                packageMatchesUid &&
                checkPermission(
                    "android.permission.MEDIA_CONTENT_CONTROL",
                    -1,
                    controller.uid
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val manager = getSystemService(Context.MEDIA_SESSION_SERVICE)
                    as? MediaSessionManager
                manager?.isTrustedForMediaControl(
                    RemoteUserInfo(controller.packageName, -1, controller.uid)
                ) == true
            } else {
                false
            }
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun sessionCommands(
        access: MediaControllerAccessPolicy.Access,
        isNotification: Boolean = false
    ): SessionCommands {
        if (!access.controlPlayback) return SessionCommands.EMPTY
        val builder =
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        builder.add(SessionCommand(CMD_ID_MODE_CYCLE, Bundle.EMPTY))
        builder.add(SessionCommand(CMD_ID_SHUFFLE_CYCLE, Bundle.EMPTY))
        if (access.editFavorites) {
            builder.add(SessionCommand(CMD_ID_STAR_TOGGLE, Bundle.EMPTY))
            builder.add(SessionCommand(CMD_ID_STAR_ADD, Bundle.EMPTY))
            builder.add(SessionCommand(CMD_ID_STAR_REMOVE, Bundle.EMPTY))
        }
        if (access.refreshArtwork && (!isNotification || BuildConfig.IS_AUTOMOTIVE)) {
            builder.add(CMD_REFRESH_ARTWORK)
        }
        return builder.build()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun playerCommands(
        access: MediaControllerAccessPolicy.Access,
        isNotification: Boolean = false
    ): Player.Commands =
        if (access.controlPlayback) {
            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .remove(Player.COMMAND_SET_SHUFFLE_MODE)
                .apply {
                    if (isNotification && !BuildConfig.IS_AUTOMOTIVE) {
                        remove(Player.COMMAND_SEEK_BACK)
                        remove(Player.COMMAND_SEEK_FORWARD)
                        remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                        remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                    }
                }
                .build()
        } else {
            Player.Commands.EMPTY
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun transportButtons(): List<CommandButton> {
        val preferences = settings
        val selectedId = currentStation()?.channelId
        val starred = selectedId != null &&
            preferences?.starredIds?.contains(selectedId) == true
        val mode = preferences?.let {
            it.playMode.effective(it.mostListenedModeEnabled)
        } ?: QueuePlayMode.SAVED_ORDER

        val actions = NativeSessionControls.playerActions(
            automotive = BuildConfig.IS_AUTOMOTIVE,
            artworkEnabled = preferences?.onlineArtworkEnabled != false,
            diagnosticMode = false
        )

        val buttons = ArrayList<CommandButton>(actions.size)
        for (action in actions) {
            when (action) {
                NativeSessionControls.PlayerAction.FAVORITE -> {
                    val compatIcon = if (starred) {
                        CommandButton.ICON_HEART_FILLED
                    } else {
                        CommandButton.ICON_HEART_UNFILLED
                    }
                    buttons += CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                        .setDisplayName(if (starred) "Remove from Favorites" else "Add to Favorites")
                        .setSessionCommand(SessionCommand(CMD_ID_STAR_TOGGLE, Bundle.EMPTY))
                        .setCustomIconResId(
                            if (starred) R.drawable.ic_star_filled_aa
                            else R.drawable.ic_star_outline_aa
                        )
                        .setExtras(
                            Bundle().apply {
                                putInt(
                                    MediaConstants.EXTRAS_KEY_COMMAND_BUTTON_ICON_COMPAT,
                                    compatIcon
                                )
                            }
                        )
                        .setEnabled(true)
                        .build()
                }

                NativeSessionControls.PlayerAction.SHUFFLE -> {
                    val iconRes = if (BuildConfig.IS_AUTOMOTIVE) {
                        when (mode) {
                            QueuePlayMode.SHUFFLE -> R.drawable.ic_play_mode_shuffle_aa
                            QueuePlayMode.MOST_LISTENED -> R.drawable.ic_play_mode_most_listened_aa
                            QueuePlayMode.SAVED_ORDER -> R.drawable.ic_play_mode_ordered_aa
                        }
                    } else {
                        when (mode) {
                            QueuePlayMode.SHUFFLE -> R.drawable.ic_session_shuffle_on
                            QueuePlayMode.MOST_LISTENED -> R.drawable.ic_play_mode_most_listened_aa
                            QueuePlayMode.SAVED_ORDER -> R.drawable.ic_session_shuffle_off
                        }
                    }
                    buttons += CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                        .setDisplayName("Play mode: ${mode.label}")
                        .setSessionCommand(SessionCommand(CMD_ID_MODE_CYCLE, Bundle.EMPTY))
                        .setCustomIconResId(iconRes)
                        .setEnabled(true)
                        .build()
                }

                NativeSessionControls.PlayerAction.TRACK_ART -> {
                    val snapshot = LivePlaybackHub.snapshot()
                    buttons += CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                        .setDisplayName(
                            if (snapshot.isArtworkPending()) "Finding track art…"
                            else "Find track art"
                        )
                        .setSessionCommand(CMD_REFRESH_ARTWORK)
                        .setCustomIconResId(R.drawable.ic_artwork_refresh)
                        .setExtras(
                            Bundle().apply {
                                selectedId?.let {
                                    putString("channelId", it)
                                    putString("stationId", it)
                                }
                            }
                        )
                        .setEnabled(true)
                        .build()
                }

                NativeSessionControls.PlayerAction.DIAGNOSTIC -> Unit
            }
        }
        return buttons
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun refreshSessionCommands() {
        if (stopped) return
        val session = librarySession ?: return
        session.setCustomLayout(transportButtons())
        for (controller in session.connectedControllers.toList()) {
            val access = controllerAccess(controller)
            val isNotification = session.isMediaNotificationController(controller)
            session.setAvailableCommands(
                controller,
                sessionCommands(access, isNotification),
                playerCommands(access, isNotification)
            )
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun customCommandAllowed(
        access: MediaControllerAccessPolicy.Access,
        action: String
    ): Boolean {
        if (!access.controlPlayback) return false
        return when (action) {
            CMD_ID_STAR_TOGGLE, CMD_ID_STAR_ADD, CMD_ID_STAR_REMOVE -> access.editFavorites
            CMD_ID_MODE_CYCLE, CMD_ID_SHUFFLE_CYCLE -> true
            CMD_REFRESH_ARTWORK.customAction -> access.refreshArtwork
            else -> false
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun dispatchCustomAction(action: String, args: Bundle): SessionResult =
        when (action) {
            CMD_ID_STAR_TOGGLE, CMD_ID_STAR_ADD, CMD_ID_STAR_REMOVE ->
                editFavorite(action, args)
            CMD_ID_MODE_CYCLE, CMD_ID_SHUFFLE_CYCLE -> {
                val preferences = settings
                if (preferences == null || stopped) {
                    SessionResult(SessionError.ERROR_INVALID_STATE)
                } else {
                    val newMode = preferences.cyclePlayMode()
                    engine?.shuffleModeEnabled = false
                    engine?.pauseAtEndOfMediaItems = shouldPauseAtEndOfMediaItems()
                    traversal.invalidateOrder()
                    refreshQueueAroundCurrent()
                    refreshSessionCommands()
                    publishBrowseChanges()
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        coordinatorIfAvailable()?.flashSubtitle("Play mode: ${newMode.label}")
                        showFeedbackToast("Play mode: ${newMode.label}")
                    } else {
                        coordinatorIfAvailable()?.render(force = true)
                    }
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
            }
            CMD_REFRESH_ARTWORK.customAction -> {
                val preferences = settings
                val requestedChannel = args.getString("channelId") ?: args.getString("stationId")
                val activeChannel = currentStation()?.channelId
                if (preferences?.onlineArtworkEnabled == false) {
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast("Online artwork is off")
                    }
                    SessionResult(SessionError.ERROR_INVALID_STATE)
                } else if (requestedChannel != null && activeChannel != null && requestedChannel != activeChannel) {
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast("Station changed")
                    }
                    SessionResult(SessionError.ERROR_INVALID_STATE)
                } else {
                    val refreshed = coordinatorIfAvailable()?.refreshArtwork() == true
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast(
                            if (refreshed) "Finding track art…"
                            else "No track information for artwork"
                        )
                    }
                    SessionResult(
                        if (refreshed) {
                            SessionResult.RESULT_SUCCESS
                        } else {
                            SessionError.ERROR_INVALID_STATE
                        }
                    )
                }
            }
            else -> SessionResult(SessionError.ERROR_NOT_SUPPORTED)
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun editFavorite(action: String, args: Bundle): SessionResult {
        if (stopped) return SessionResult(SessionError.ERROR_INVALID_STATE)
        val stationCatalog = catalog ?: return SessionResult(SessionError.ERROR_BAD_VALUE)
        val preferences = settings ?: return SessionResult(SessionError.ERROR_BAD_VALUE)
        val customBrowseMediaId = args.getString(KEY_CUSTOM_BROWSER_ACTION_MEDIA_ITEM_ID)
        val channelId = args.getString("channelId")
        val mediaId = args.getString("mediaId")
        val station = when {
            customBrowseMediaId != null ->
                stationForMediaId(resolver().canonicalParent(customBrowseMediaId))
            channelId != null -> {
                if (channelId.isBlank() || channelId.length > CatalogLimits.MAX_ID) {
                    null
                } else {
                    validStation(stationCatalog.findById(channelId))
                }
            }
            mediaId != null -> stationForMediaId(resolver().canonicalParent(mediaId))
            else -> currentStation()
        } ?: return SessionResult(SessionError.ERROR_BAD_VALUE)

        when (action) {
            CMD_ID_STAR_TOGGLE -> preferences.toggleStar(station.channelId)
            CMD_ID_STAR_ADD -> {
                preferences.starredIds = preferences.starredIds + station.channelId
                val currentOrder = preferences.presetOrder
                if (currentOrder.isNotEmpty() && station.channelId !in currentOrder) {
                    preferences.presetOrder = currentOrder + station.channelId
                }
            }
            CMD_ID_STAR_REMOVE ->
                preferences.starredIds = preferences.starredIds - station.channelId
        }
        scheduleQueueRefresh()
        refreshSessionCommands()
        return SessionResult(SessionResult.RESULT_SUCCESS)
    }

    private fun showFeedbackToast(message: String) {
        runCatching {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun publishBrowseChanges() {
        if (stopped || !libraryDependenciesAvailable()) return
        val session = librarySession ?: return
        val tree = resolver()
        val styleParams = LibraryParams.Builder().setExtras(tree.rootExtras()).build()
        val defaultParents = buildSet {
            add(ROUTE_HOME)
            add(ROUTE_CURRENT)
            add(ROUTE_STARRED)
            add(ROUTE_CATALOG)
            add(ROUTE_LISTS)
            add(ROUTE_HISTORY)
            add(ROUTE_CATEGORIES)
            add(tree.activeParent())
        }
        val targets = LinkedHashMap<MediaSession.ControllerInfo, MutableSet<String>>()
        for ((browser, parents) in subscriptions) {
            if (parents.isNotEmpty()) {
                targets.getOrPut(browser) { LinkedHashSet() }.addAll(parents)
            }
        }
        for (controller in session.connectedControllers.toList()) {
            if (controller !in targets) {
                targets[controller] = LinkedHashSet(defaultParents)
            }
        }
        val itemCounts = HashMap<String, Int>()
        for ((browser, parents) in targets) {
            if (!controllerAccess(browser).controlPlayback) continue
            for (parent in parents) {
                val count = itemCounts.getOrPut(parent) { tree.childCount(parent) }
                session.notifyChildrenChanged(browser, parent, count, styleParams)
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun newLibraryCallback(): MediaLibrarySession.Callback =
        object : MediaLibrarySession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val access = controllerAccess(controller)
                if (stopped || !access.controlPlayback) {
                    return MediaSession.ConnectionResult.reject()
                }
                val isNotification = session.isMediaNotificationController(controller)
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands(access, isNotification))
                    .setAvailablePlayerCommands(playerCommands(access, isNotification))
                    .setCustomLayout(transportButtons())
                    .build()
            }

            override fun onDisconnected(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ) {
                subscriptions.remove(controller)
                forgetArtworkPage(controller, null)
            }

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val allowed = !stopped && controllerAccess(controllerInfo).controlPlayback
                val event = if (intent.action == Intent.ACTION_MEDIA_BUTTON) {
                    mediaKeyEvent(intent)
                } else {
                    null
                }
                if (BuildConfig.IS_AUTOMOTIVE && event != null) {
                    Log.i(
                        LOG_TAG,
                        "AAOS media button: key=${event.keyCode} action=${event.action} " +
                            "repeat=${event.repeatCount} pkg=${controllerInfo.packageName} " +
                            "uid=${controllerInfo.uid} trusted=${controllerInfo.isTrusted} " +
                            "allowed=$allowed"
                    )
                }
                if (!allowed) return true
                if (intent.action != Intent.ACTION_MEDIA_BUTTON || event == null) return false
                if (BuildConfig.IS_AUTOMOTIVE) {
                    val delta = when (event.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_NEXT,
                        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> 1
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
                        KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> -1
                        else -> 0
                    }
                    if (delta != 0) {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            navigateStationOrder(delta)
                        }
                        return true
                    }
                }
                return (application as? StreamingRadioApp)
                    ?.handleRemoteMediaButton(event) == true
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                val access = controllerAccess(controller)
                if (stopped || !customCommandAllowed(access, customCommand.customAction)) {
                    return Futures.immediateFuture(
                        SessionResult(SessionError.ERROR_PERMISSION_DENIED)
                    )
                }
                return Futures.immediateFuture(
                    dispatchCustomAction(customCommand.customAction, args)
                )
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<MediaItem>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                val tree = resolver()
                if (params?.isRecent == true) {
                    val recentParams = LibraryParams.Builder()
                        .setRecent(true)
                        .setExtras(tree.rootExtras())
                        .build()
                    return Futures.immediateFuture(LibraryResult.ofItem(tree.recentRoot(), recentParams))
                }
                val rootParams = LibraryParams.Builder().setExtras(tree.rootExtras()).build()
                return Futures.immediateFuture(LibraryResult.ofItem(tree.root(), rootParams))
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                val matches = catalog?.search(query).orEmpty()
                session.notifySearchResultChanged(browser, query, matches.size, params)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                if (page < 0 || pageSize <= 0) {
                    return libraryError(SessionError.ERROR_BAD_VALUE)
                }
                val tree = resolver()
                val matches = catalog?.search(query).orEmpty()
                val items = BrowsePage.map(matches, page, pageSize) { station ->
                    tree.stationItem(station, ROUTE_CATALOG)
                }
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<MediaItem>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                val item = resolver().item(mediaId)
                    ?: return libraryError(SessionError.ERROR_BAD_VALUE)
                return Futures.immediateFuture(LibraryResult.ofItem(item, null))
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                if (page < 0 || pageSize <= 0) {
                    return libraryError(SessionError.ERROR_BAD_VALUE)
                }
                val items = resolver().children(parentId, page, pageSize)
                    ?: return libraryError(SessionError.ERROR_BAD_VALUE)
                rememberArtworkPage(browser, parentId, items)
                return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
            }

            override fun onSubscribe(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                val items = resolver().children(parentId, 0, Int.MAX_VALUE)
                    ?: return libraryError(SessionError.ERROR_BAD_VALUE)
                subscriptions.getOrPut(browser) { LinkedHashSet() }.add(parentId)
                session.notifyChildrenChanged(browser, parentId, items.size, params)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onUnsubscribe(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String
            ): ListenableFuture<LibraryResult<Void>> {
                if (stopped || !controllerAccess(browser).controlPlayback) {
                    return libraryError(SessionError.ERROR_PERMISSION_DENIED)
                }
                subscriptions[browser]?.let { parents ->
                    parents.remove(parentId)
                    if (parents.isEmpty()) subscriptions.remove(browser)
                }
                forgetArtworkPage(browser, parentId)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                if (stopped || !controllerAccess(controller).controlPlayback) {
                    return deniedPlayback()
                }
                return selectionFuture { resolveResumption() }
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                if (stopped || !controllerAccess(controller).controlPlayback) {
                    return deniedPlayback()
                }
                return selectionFuture {
                    resolveSelection(mediaItems, startIndex, startPositionMs)
                }
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>
            ): ListenableFuture<List<MediaItem>> {
                if (stopped || !controllerAccess(controller).controlPlayback) {
                    return deniedPlayback()
                }
                return try {
                    val tree = resolver()
                    val parent = tree.activeParent()
                    val resolved = mediaItems.map { request ->
                        val station = stationForMediaId(tree.canonicalParent(request.mediaId))
                            ?: throw IllegalArgumentException("Unknown station")
                        tree.stationItem(station, parent)
                    }
                    Futures.immediateFuture(resolved)
                } catch (failure: Exception) {
                    Futures.immediateFailedFuture(failure)
                }
            }
        }

    @Suppress("DEPRECATION")
    private fun mediaKeyEvent(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun <T : Any> libraryError(code: Int): ListenableFuture<LibraryResult<T>> =
        Futures.immediateFuture(LibraryResult.ofError<T>(code))

    private fun <T> deniedPlayback(): ListenableFuture<T> =
        Futures.immediateFailedFuture(SecurityException("Playback access denied"))

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun selectionFuture(
        resolve: () -> MediaSession.MediaItemsWithStartPosition
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        try {
            Futures.immediateFuture(resolve())
        } catch (failure: Exception) {
            Futures.immediateFailedFuture(failure)
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolveResumption(): MediaSession.MediaItemsWithStartPosition {
        val player = engine
        if (player != null && player.currentMediaItem != null && player.mediaItemCount > 0) {
            val loaded = loadedItems(player)
            return MediaSession.MediaItemsWithStartPosition(
                loaded,
                player.currentMediaItemIndex.coerceIn(loaded.indices),
                player.currentPosition
            )
        }

        val station = validStation(catalog?.preferredResumeStation())
            ?: throw IllegalStateException("No station is available to resume")
        val parent = activateCollection(resolver().activeParent())
        return selectionQueue(station, parent, C.TIME_UNSET)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolveSelection(
        requests: List<MediaItem>,
        requestedIndex: Int,
        requestedPositionMs: Long
    ): MediaSession.MediaItemsWithStartPosition {
        if (requests.isEmpty()) {
            return MediaSession.MediaItemsWithStartPosition(
                emptyList(),
                C.INDEX_UNSET,
                C.TIME_UNSET
            )
        }

        val loadedChannel = currentStation()?.channelId
        val selectedIndex = if (requestedIndex == C.INDEX_UNSET) {
            if (loadedChannel == null) {
                0
            } else {
                requests.indexOfFirst { requestedStation(it)?.channelId == loadedChannel }
                    .takeIf { it >= 0 } ?: 0
            }
        } else {
            requestedIndex
        }
        if (selectedIndex !in requests.indices) {
            throw IllegalArgumentException("Invalid station selection index")
        }

        val request = requests[selectedIndex]
        val tree = resolver()
        val canonicalId = tree.canonicalParent(request.mediaId)
        if (tree.isCollection(canonicalId)) {
            val parent = if (canonicalId == ROUTE_CURRENT) {
                tree.activeParent()
            } else {
                canonicalId
            }
            val members = tree.members(parent)
            val selected = members.firstOrNull { it.channelId == loadedChannel }
                ?: members.firstOrNull()
                ?: run {
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast("${tree.label(parent)} has no stations")
                    }
                    throw IllegalArgumentException("The collection is empty")
                }
            val activeParent = activateCollection(parent)
            return selectionQueue(selected, activeParent, C.TIME_UNSET)
        }

        val selected = stationForMediaId(canonicalId)
            ?: request.requestMetadata.searchQuery?.takeIf { it.isNotBlank() }?.let { query ->
                catalog?.search(query)?.firstOrNull()?.let(::validStation)
            }
            ?: if (canonicalId.isBlank() && request.requestMetadata.searchQuery.isNullOrBlank()) {
                validStation(catalog?.preferredResumeStation())
            } else {
                null
            }
            ?: throw IllegalArgumentException("Unknown station")
        val clickedParent = RadioStation.extractScopeParent(request.mediaId)
            ?.let { tree.canonicalParent(it) }
            ?.takeIf { tree.isCollection(it) }
        val explicitSelection = request.mediaId.startsWith("$PHONE_SELECTION_PREFIX/") ||
            request.mediaId.startsWith("${PHONE_SELECTION_PREFIX}ch:")
        val activePreference = checkNotNull(settings).activeBrowseParent
        val scope = CollectionQueue.stationScope(
            active = activePreference.takeIf { it.isNotBlank() }.orEmpty(),
            clickedParent = clickedParent,
            explicitSelection = explicitSelection
        )
        val parent = activateCollection(scope)
        return selectionQueue(selected, parent, requestedPositionMs)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun selectionQueue(
        selected: RadioStation,
        parent: String,
        requestedPositionMs: Long
    ): MediaSession.MediaItemsWithStartPosition {
        val tree = resolver()
        val members = CollectionQueue.withSelected(
            tree.members(parent),
            selected
        ) { it.channelId }
        val player = engine
        val retainedItem = player?.currentMediaItem?.takeIf {
            RadioStation.parseChannelId(it.mediaId) == selected.channelId
        }
        val items = members.map { member ->
            if (member.channelId == selected.channelId && retainedItem != null) {
                retainedItem
            } else {
                tree.stationItem(member, parent)
            }
        }
        val position = when {
            retainedItem != null && player != null -> player.currentPosition
            requestedPositionMs >= 0L -> requestedPositionMs
            else -> C.TIME_UNSET
        }

        return MediaSession.MediaItemsWithStartPosition(
            items,
            members.indexOfFirst { it.channelId == selected.channelId },
            position
        )
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun bindForTest(
        settings: AppPreferences,
        catalog: StationCatalog,
        player: ExoPlayer,
        composer: SessionMetadataComposer
    ) {
        metadataCoordinator?.close()
        metadataCoordinator = null
        stopDurationTracking(false)
        cancelQueuedRefresh()

        preferenceListener?.let { this.settings?.stopObservingChanges(it) }
        preferenceListener = null
        registeredPlayerListener?.let { engine?.removeListener(it) }
        registeredPlayerListener = null
        recovery?.stop()
        recovery = null

        playlistSyncJob?.cancel()
        playlistSyncJob = null
        catalogObservationJob?.cancel()
        catalogObservationJob = null
        artworkRequests?.close()
        artworkRequests = null
        artworkBatchJob?.cancel()
        artworkBatchJob = null
        artworkObservationJob?.cancel()
        artworkObservationJob = null

        if (!serviceScope.isActive) {
            serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }

        this.settings = settings
        this.catalog = catalog
        this.engine = player
        this.composer = composer
        appliedBufferTier = settings.bufferTierIndex
        artworkUri = null
        observedChannelId = null
        stopped = false
        editingNeighbors = false
        rejoiningPhoneStream = false
        player.shuffleModeEnabled = false
        navigationProxy = createNavigationProxy(player)
        restoreStationTraversal()
        coordinator().stationChanged(currentStation()?.channelId)
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun createTestPlayerListener(): Player.Listener = newPlayerListener()

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun createTestLibraryCallback(): MediaLibrarySession.Callback =
        newLibraryCallback()

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun metadataCoordinatorForTest(): StreamMetadataCoordinator = coordinator()

    @androidx.annotation.OptIn(UnstableApi::class)
    companion object {
        const val ROUTE_HOME: String = "root"
        const val ROUTE_CURRENT: String = "browse/current"
        const val ROUTE_STARRED: String = "browse/starred"
        const val ROUTE_CATALOG: String = "browse/library"
        const val ROUTE_LISTS: String = "browse/lists"
        const val ROUTE_HISTORY: String = "browse/history"
        const val ROUTE_CATEGORIES: String = "browse/categories"
        const val ROUTE_CATEGORY_PREFIX: String = "browse/category/"

        internal const val PHONE_SELECTION_PREFIX: String = "/phone-select"
        internal const val COLLECTION_PREFIX: String = "/collection"
        private const val LEGACY_CONTROLLER_PACKAGE: String =
            "android.media.session.MediaController"

        const val CMD_ID_STAR_TOGGLE: String =
            "com.impostorlabs.streamingradio.action.STAR_TOGGLE"
        const val CMD_ID_MODE_CYCLE: String =
            "com.impostorlabs.streamingradio.action.CYCLE_PLAY_MODE"
        const val CMD_ID_SHUFFLE_CYCLE: String =
            "com.impostorlabs.streamingradio.action.CYCLE_SHUFFLE"
        const val CMD_ID_STAR_ADD: String =
            "com.impostorlabs.streamingradio.action.STAR_ADD"
        const val CMD_ID_STAR_REMOVE: String =
            "com.impostorlabs.streamingradio.action.STAR_REMOVE"

        val CMD_REFRESH_ARTWORK: SessionCommand = SessionCommand(
            "com.impostorlabs.streamingradio.REFRESH_ARTWORK",
            Bundle.EMPTY
        )

        private const val ARTWORK_BATCH_SIZE: Int = 128
        private const val LISTENING_CHECKPOINT_MS: Long = 60_000L
        private const val PERIODIC_PLAYLIST_SYNC_MS: Long = 60_000L
        private const val STALE_RESUME_MS: Long = 10_000L
        private const val CONNECTING_GRACE_EXTRA_MS: Long = 2_000L
        private const val HTTP_CONNECT_TIMEOUT_MS: Int = 15_000
        private const val HTTP_READ_TIMEOUT_MS: Int = 20_000
        private const val NAVIGATION_PREFERENCES: String = "station_navigation"
        private const val NAVIGATION_STATE: String = "state"
        private const val KEY_CUSTOM_BROWSER_ACTION_MEDIA_ITEM_ID: String =
            "androidx.media.utils.extras.KEY_CUSTOM_BROWSER_ACTION_MEDIA_ITEM_ID"
        private const val LOG_TAG: String = "StreamingRadioService"
    }
}
