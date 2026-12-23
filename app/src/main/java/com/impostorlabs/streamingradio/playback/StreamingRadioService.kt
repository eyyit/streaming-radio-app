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
import com.google.common.util.concurrent.SettableFuture
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.StreamingRadioApp
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.CatalogLimits
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.PlaybackDurationTracker
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.data.StreamBufferTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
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
    private var sessionStateObservationJob: Job? = null
    private var checkpointJob: Job? = null
    private var connectingGraceJob: Job? = null
    private var discoverFetchDeferred: Deferred<List<RadioStation>>? = null
    @Volatile
    private var discoverEntries: List<DirectoryLookupClient.DirectoryStation> = emptyList()
    @Volatile
    private var discoverStations: List<RadioStation> = emptyList()
    @Volatile
    private var discoverLoadedAtMs: Long = 0L
    @Volatile
    private var discoverLoadFailed: Boolean = false
    @VisibleForTesting
    internal var discoverLoaderForTest: (suspend () -> DirectoryLookupClient.StationSearchOutcome)? = null
    private var emptyLibraryErrorActive: Boolean = false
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
    private val androidAutoControllers =
        LinkedHashSet<MediaSession.ControllerInfo>()
    @androidx.annotation.OptIn(UnstableApi::class)
    private val artworkPageCoordinator by lazy {
        StationArtworkPageCoordinator(
            context = this,
            scopeProvider = { serviceScope },
            isStopped = { stopped },
            isOnlineArtworkEnabled = { settings?.onlineArtworkEnabled == true },
            libraryDependenciesAvailable = ::libraryDependenciesAvailable,
            catalogProvider = { catalog },
            currentStationProvider = ::currentStation,
            validStation = ::validStation,
            stationForMediaId = ::stationForMediaId,
            activeCollectionMembers = {
                val tree = resolver()
                tree.members(activeQueueParent(tree))
            },
            playerLooperProvider = { engine?.applicationLooper },
            onStationArtworkReady = {
                coordinatorIfAvailable()?.render(force = true)
                publishBrowseChanges()
            },
            batchSize = ARTWORK_BATCH_SIZE,
            logTag = LOG_TAG
        )
    }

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
        primeInitialResumption(player)

        val listener = newPlayerListener()
        registeredPlayerListener = listener
        player.addListener(listener)

        recovery = createRecoveryCoordinator(player)
        librarySession = openLibrarySession(proxy)
        recovery?.start()
        publishRecoveryState()

        coordinator().stationChanged(currentStation()?.channelId)
        refreshQueueAroundCurrent()
        refreshSessionCommands()
        publishTransport(player)

        startArtworkObservation()
        startSessionStateObservation()
        startPreferenceObservation()
        startCatalogObservation()
        restartPlaylistSynchronization()
        if (BuildConfig.IS_AUTOMOTIVE && catalog?.all().isNullOrEmpty()) {
            ensureDiscoverLoaded()
        }
        syncEmptyLibraryErrorState()
        requestStationArtwork()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onGetSession(
        controllerInfo: MediaSession.ControllerInfo
    ): MediaLibrarySession? = if (stopped) null else librarySession

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = engine
        if (BuildConfig.IS_AUTOMOTIVE || isAndroidAutoConnected()) {
            if (
                player == null ||
                !player.playWhenReady ||
                player.mediaItemCount == 0 ||
                player.playbackState == Player.STATE_ENDED
            ) {
                stopSelf()
            }
            return
        }
        player?.playWhenReady = false
        player?.stop()
        stopSelf()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onDestroy() {
        stopped = true

        artworkPageCoordinator.stop()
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
        discoverFetchDeferred?.cancel()
        discoverFetchDeferred = null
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
        androidAutoControllers.clear()
        hasActiveAndroidAutoSession = false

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
        discoverEntries = emptyList()
        discoverStations = emptyList()
        discoverLoadedAtMs = 0L
        discoverLoadFailed = false
        emptyLibraryErrorActive = false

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

    private fun shouldPauseAtEndOfMediaItems(): Boolean = true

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
    internal fun isAndroidAutoConnected(): Boolean =
        !BuildConfig.IS_AUTOMOTIVE && (
            androidAutoControllers.isNotEmpty() ||
                librarySession?.connectedControllers?.any(AndroidAutoHost::isAndroidAutoController) == true
            )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun onControllerConnected(controller: MediaSession.ControllerInfo) {
        if (!AndroidAutoHost.isAndroidAutoController(controller)) return
        val wasConnected = androidAutoControllers.isNotEmpty()
        androidAutoControllers.add(controller)
        hasActiveAndroidAutoSession = isAndroidAutoConnected()
        if (!wasConnected) {
            refreshForAndroidAutoStateChange()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun onControllerDisconnected(controller: MediaSession.ControllerInfo) {
        if (!androidAutoControllers.remove(controller)) return
        val stillConnected = isAndroidAutoConnected()
        hasActiveAndroidAutoSession = stillConnected
        if (!stillConnected) {
            refreshForAndroidAutoStateChange()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun refreshForAndroidAutoStateChange() {
        if (stopped || !libraryDependenciesAvailable()) return
        refreshQueueAroundCurrent()
        coordinatorIfAvailable()?.render(force = true)
        refreshSessionCommands()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolver(
        controller: MediaSession.ControllerInfo? = null
    ): BrowseTreeResolver =
        BrowseTreeResolver(
            this,
            checkNotNull(catalog) { "Station catalog is not bound" },
            checkNotNull(settings) { "Preferences are not bound" },
            checkNotNull(composer) { "Metadata composer is not bound" },
            BuildConfig.IS_AUTOMOTIVE,
            discoverStations = { discoverStations },
            isAndroidAuto = AndroidAutoHost.isAndroidAutoController(controller) ||
                (controller == null && isAndroidAutoConnected())
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun activeQueueParent(tree: BrowseTreeResolver = resolver()): String {
        if (traversalParent == ROUTE_DISCOVER && discoverStations.isNotEmpty()) {
            return ROUTE_DISCOVER
        }
        return tree.activeParent()
    }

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
                tree.label(activeQueueParent(tree))
            },
            hideTrackArtwork = { false },
            readArtworkUri = { artworkUri },
            writeArtworkUri = { artworkUri = it },
            isAndroidAuto = ::isAndroidAutoConnected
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
        val saved = validStation(catalog?.findByMediaId(mediaId))
        if (saved != null) return saved
        val channelId = RadioStation.parseChannelId(mediaId) ?: return null
        return validStation(discoverStations.firstOrNull { it.channelId == channelId })
    }

    private fun discoverEntryForStation(
        station: RadioStation
    ): DirectoryLookupClient.DirectoryStation? =
        discoverEntries.firstOrNull {
            val mapped = it.toRadioStation()
            mapped.channelId == station.channelId || mapped.streamUri == station.streamUri
        }

    private fun searchStations(query: String): List<RadioStation> {
        val saved = catalog?.search(query).orEmpty()
        val trimmed = query.trim()
        val discover = if (trimmed.isEmpty()) {
            discoverStations
        } else {
            discoverStations.filter { station ->
                station.title.contains(trimmed, ignoreCase = true) ||
                    station.category.contains(trimmed, ignoreCase = true)
            }
        }
        if (discover.isEmpty()) return saved
        val seen = HashSet<String>(saved.size + discover.size)
        val combined = ArrayList<RadioStation>(saved.size + discover.size)
        for (station in saved) {
            if (seen.add(station.channelId)) combined += station
        }
        for (station in discover) {
            if (seen.add(station.channelId)) combined += station
        }
        return combined
    }

    private fun discoverCacheFresh(): Boolean =
        discoverStations.isNotEmpty() &&
            SystemClock.elapsedRealtime() - discoverLoadedAtMs < DISCOVER_CACHE_TTL_MS

    private fun startDiscoverFetch(): Deferred<List<RadioStation>> {
        val existing = discoverFetchDeferred
        if (existing != null && existing.isActive) return existing
        val deferred = serviceScope.async {
            val outcome = try {
                discoverLoaderForTest?.invoke() ?: DirectoryLookupClient.searchStations(
                    filter = DirectoryLookupClient.DirectoryFilter.POPULAR,
                    limit = DISCOVER_STATION_LIMIT,
                    timeoutMs = DISCOVER_FETCH_TIMEOUT_MS
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                DirectoryLookupClient.StationSearchOutcome.Failure
            }

            when (outcome) {
                is DirectoryLookupClient.StationSearchOutcome.Success -> {
                    val seen = HashSet<String>()
                    val entries = ArrayList<DirectoryLookupClient.DirectoryStation>()
                    val stations = ArrayList<RadioStation>()
                    val savedByUri = catalog?.all().orEmpty().associateBy { it.streamUri }
                    for (entry in outcome.stations) {
                        val base = validStation(entry.toRadioStation()) ?: continue
                        val candidate = savedByUri[base.streamUri] ?: base
                        if (seen.add(candidate.channelId)) {
                            entries += entry
                            stations += candidate
                        }
                    }
                    discoverEntries = entries
                    discoverStations = stations
                    discoverLoadedAtMs = SystemClock.elapsedRealtime()
                    discoverLoadFailed = stations.isEmpty()
                    if (!stopped) {
                        syncEmptyLibraryErrorState()
                        publishBrowseChanges()
                    }
                    stations
                }

                DirectoryLookupClient.StationSearchOutcome.Failure -> {
                    discoverLoadFailed = discoverStations.isEmpty()
                    if (!stopped) {
                        syncEmptyLibraryErrorState()
                        publishBrowseChanges()
                    }
                    discoverStations
                }
            }
        }
        discoverFetchDeferred = deferred
        deferred.invokeOnCompletion {
            if (discoverFetchDeferred === deferred) {
                discoverFetchDeferred = null
            }
        }
        return deferred
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun ensureDiscoverLoaded() {
        if (stopped || discoverCacheFresh()) return
        startDiscoverFetch()
    }

    private fun browseDirectoryResolutionExtras(): Bundle {
        val extras = Bundle().apply {
            putString(
                MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT,
                BROWSE_DIRECTORY_ACTION_LABEL
            )
        }
        val prefsIntent = Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(packageName)
        val activityInfo = packageManager.queryIntentActivities(prefsIntent, 0)
            .firstOrNull()
            ?.activityInfo
        if (activityInfo != null) {
            val explicitIntent = Intent(prefsIntent)
                .setComponent(ComponentName(activityInfo.packageName, activityInfo.name))
                .putExtra(EXTRA_INITIAL_SCREEN, SCREEN_BROWSE_DIRECTORY)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_BROWSE_DIRECTORY,
                explicitIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            extras.putParcelable(
                MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT,
                pendingIntent
            )
        }
        return extras
    }

    @VisibleForTesting
    @androidx.annotation.OptIn(UnstableApi::class)
    internal fun emptyLibraryPlaybackExceptionForTest(): PlaybackException? =
        if (emptyLibraryErrorActive) {
            PlaybackException(
                EMPTY_LIBRARY_MESSAGE,
                null,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                browseDirectoryResolutionExtras()
            )
        } else {
            null
        }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun syncEmptyLibraryErrorState() {
        val shouldShowError = BuildConfig.IS_AUTOMOTIVE &&
            catalog?.all().isNullOrEmpty() &&
            discoverStations.isEmpty() &&
            discoverLoadFailed &&
            engine?.currentMediaItem == null
        val session = librarySession
        if (shouldShowError) {
            val extras = browseDirectoryResolutionExtras()
            session?.setPlaybackException(
                PlaybackException(
                    EMPTY_LIBRARY_MESSAGE,
                    null,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    extras
                )
            )
            emptyLibraryErrorActive = true
        } else if (emptyLibraryErrorActive) {
            session?.setPlaybackException(null)
            emptyLibraryErrorActive = false
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun loadDiscoverChildren(
        browser: MediaSession.ControllerInfo,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (discoverCacheFresh()) {
            val items = resolver().children(ROUTE_DISCOVER, page, pageSize)
                ?: ImmutableList.of()
            rememberArtworkPage(browser, ROUTE_DISCOVER, items)
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
        }

        val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
        val deferred = startDiscoverFetch()
        serviceScope.launch {
            try {
                val stations = deferred.await()
                if (stopped || !libraryDependenciesAvailable()) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_INVALID_STATE))
                    return@launch
                }
                if (stations.isEmpty()) {
                    syncEmptyLibraryErrorState()
                    future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                    return@launch
                }
                val items = resolver().children(ROUTE_DISCOVER, page, pageSize)
                    ?: ImmutableList.of()
                rememberArtworkPage(browser, ROUTE_DISCOVER, items)
                future.set(LibraryResult.ofItemList(items, params))
            } catch (_: CancellationException) {
                future.set(LibraryResult.ofError(SessionError.ERROR_SESSION_SKIP_LIMIT_REACHED))
            } catch (_: Exception) {
                discoverLoadFailed = discoverStations.isEmpty()
                syncEmptyLibraryErrorState()
                future.set(LibraryResult.ofItemList(ImmutableList.of(), params))
            }
        }
        return future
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
        val members = tree.members(activeQueueParent(tree))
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
        val parent = activeQueueParent(tree)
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
            val parent = activeQueueParent(tree)
            alignTraversal(parent)
            val members = CollectionQueue.withSelected(
                tree.members(parent),
                selected
            ) { it.channelId }
            val ids = members.map { it.channelId }

            if (ids.size <= 1) {
                reconcilePreviousNeighbor(player, null, parent, tree)
                reconcileNextNeighbor(player, null, parent, tree)
            } else if (isShuffleMode()) {
                val previousId = traversal.peekPrevious(ids.toSet(), selected.channelId)
                    ?.takeUnless { it == selected.channelId }
                val nextId = traversal.peekNext(ids, selected.channelId)
                    ?.takeUnless { it == selected.channelId }
                val previousStation = members.firstOrNull { it.channelId == previousId }
                val nextStation = members.firstOrNull { it.channelId == nextId }
                if (isAndroidAutoConnected() && !BuildConfig.IS_AUTOMOTIVE) {
                    val leading = listOfNotNull(previousStation)
                    val excluded = buildSet {
                        add(selected.channelId)
                        previousStation?.let { add(it.channelId) }
                        nextStation?.let { add(it.channelId) }
                    }
                    val trailingLimit = (MAX_ANDROID_AUTO_QUEUE_ITEMS - leading.size - 1).coerceAtLeast(0)
                    val trailing = (listOfNotNull(nextStation) + members.filter { it.channelId !in excluded })
                        .take(trailingLimit)
                    reconcileOrderedQueue(
                        player = player,
                        leading = leading,
                        trailing = trailing,
                        parent = parent,
                        tree = tree
                    )
                } else {
                    reconcilePreviousNeighbor(player, previousStation, parent, tree)
                    reconcileNextNeighbor(player, nextStation, parent, tree)
                }
            } else {
                val selectedIndex = members.indexOfFirst { it.channelId == selected.channelId }
                if (selectedIndex >= 0) {
                    reconcileOrderedQueue(
                        player = player,
                        leading = members.take(selectedIndex),
                        trailing = members.drop(selectedIndex + 1),
                        parent = parent,
                        tree = tree
                    )
                }
            }
            saveStationTraversal()
        } finally {
            editingNeighbors = false
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun reconcileOrderedQueue(
        player: ExoPlayer,
        leading: List<RadioStation>,
        trailing: List<RadioStation>,
        parent: String,
        tree: BrowseTreeResolver
    ) {
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex == C.INDEX_UNSET) return

        val leadingUnchanged = currentIndex == leading.size &&
            leading.indices.all { i ->
                val item = player.getMediaItemAt(i)
                RadioStation.parseChannelId(item.mediaId) == leading[i].channelId &&
                    item.localConfiguration?.uri?.toString() == leading[i].streamUri
            }
        if (!leadingUnchanged) {
            if (currentIndex > 0) {
                player.removeMediaItems(0, currentIndex)
            }
            if (leading.isNotEmpty()) {
                player.addMediaItems(0, leading.map { tree.stationItem(it, parent) })
            }
        }

        val updatedIndex = player.currentMediaItemIndex
        if (updatedIndex == C.INDEX_UNSET) return
        val firstFollowing = updatedIndex + 1
        val followingCount = player.mediaItemCount - firstFollowing
        val trailingUnchanged = followingCount == trailing.size &&
            trailing.indices.all { i ->
                val item = player.getMediaItemAt(firstFollowing + i)
                RadioStation.parseChannelId(item.mediaId) == trailing[i].channelId &&
                    item.localConfiguration?.uri?.toString() == trailing[i].streamUri
            }
        if (!trailingUnchanged) {
            if (followingCount > 0) {
                player.removeMediaItems(firstFollowing, player.mediaItemCount)
            }
            if (trailing.isNotEmpty()) {
                player.addMediaItems(firstFollowing, trailing.map { tree.stationItem(it, parent) })
            }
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
            val item = player.getMediaItemAt(0)
            index == 1 &&
                RadioStation.parseChannelId(item.mediaId) == previous.channelId &&
                item.localConfiguration?.uri?.toString() == previous.streamUri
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
            val item = player.getMediaItemAt(firstFollowing)
            followingCount == 1 &&
                RadioStation.parseChannelId(item.mediaId) == next.channelId &&
                item.localConfiguration?.uri?.toString() == next.streamUri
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
        val parent = activeQueueParent(resolver())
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
                player.playbackState == Player.STATE_ENDED &&
                player.playWhenReady
            ) {
                rejoinCurrentStream()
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
                !playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM
            ) {
                rejoinCurrentStream()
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
            alignTraversal(activeQueueParent(resolver()))
            traversal.observe(station.channelId)
            settings?.recordVisit(station.channelId)
            saveStationTraversal()
        }
        syncEmptyLibraryErrorState()
        scheduleQueueRefresh()
        refreshSessionCommands()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun rejoinCurrentStream() {
        // An attached coordinator owns EOF, connectivity and pause authorization.
        // Keep this fallback only for service bindings without a coordinator.
        if (recovery != null || stopped || rejoiningPhoneStream) return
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
                AppPreferences.KEY_SHOW_RELEASE_YEAR,
                AppPreferences.KEY_SHOW_AUDIO_QUALITY ->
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
                    syncEmptyLibraryErrorState()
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
        artworkPageCoordinator.start()
    }

    private fun requestStationArtwork() {
        artworkPageCoordinator.request()
    }

    private fun rememberArtworkPage(
        browser: MediaSession.ControllerInfo,
        parentId: String,
        items: List<MediaItem>
    ) {
        artworkPageCoordinator.rememberPage(browser, parentId, items)
    }

    private fun forgetArtworkPage(
        browser: MediaSession.ControllerInfo,
        parentId: String?
    ) {
        artworkPageCoordinator.forgetPage(browser, parentId)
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
            trusted = controller.isTrusted || verifiedSystemMediaTrust(controller)
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun verifiedSystemMediaTrust(
        controller: MediaSession.ControllerInfo
    ): Boolean {
        val isLegacy =
            controller.controllerVersion ==
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
        val isSystemMediaSentinel =
            controller.packageName == LEGACY_CONTROLLER_PACKAGE ||
                controller.packageName == Intent.ACTION_MEDIA_BUTTON

        if (controller.uid < 0) {
            // Media3's MediaSessionService / MediaButtonReceiver and AAOS CarInputService
            // can construct a legacy media-button controller with UNKNOWN_UID (-1).
            return BuildConfig.IS_AUTOMOTIVE && isLegacy && isSystemMediaSentinel
        }

        val isSystemUid =
            controller.uid == android.os.Process.SYSTEM_UID ||
                controller.uid % 100_000 == android.os.Process.SYSTEM_UID
        val isBluetoothUid =
            controller.uid == BLUETOOTH_UID ||
                controller.uid % 100_000 == BLUETOOTH_UID

        return try {
            val packages = packageManager.getPackagesForUid(controller.uid)
            val packageMatchesUid = packages?.contains(controller.packageName) == true
            val crossUserHidden = BuildConfig.IS_AUTOMOTIVE && packages == null
            if (
                isSystemUid &&
                (isSystemMediaSentinel ||
                    controller.packageName == "android" ||
                    controller.packageName == "com.android.car" ||
                    crossUserHidden)
            ) {
                return true
            }
            if (
                isBluetoothUid &&
                (controller.packageName == "com.android.bluetooth" ||
                    controller.packageName == "com.google.android.bluetooth")
            ) {
                return true
            }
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
        isNotification: Boolean = false,
        isAndroidAuto: Boolean = false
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
        if (access.refreshArtwork && (!isNotification || BuildConfig.IS_AUTOMOTIVE || isAndroidAuto)) {
            builder.add(CMD_REFRESH_ARTWORK)
        }
        return builder.build()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun playerCommands(
        access: MediaControllerAccessPolicy.Access,
        isNotification: Boolean = false,
        isAndroidAuto: Boolean = false
    ): Player.Commands =
        if (access.controlPlayback) {
            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .remove(Player.COMMAND_SET_SHUFFLE_MODE)
                .remove(Player.COMMAND_SET_REPEAT_MODE)
                .apply {
                    if ((isNotification || isAndroidAuto) && !BuildConfig.IS_AUTOMOTIVE) {
                        remove(Player.COMMAND_SEEK_BACK)
                        remove(Player.COMMAND_SEEK_FORWARD)
                        remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                        remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                    }
                }
                .build()
        } else if (BuildConfig.IS_AUTOMOTIVE) {
            // Allow vehicle steering-wheel bridges and third-party media controllers on AAOS
            // to send standard transport controls without exposing custom/library mutations.
            Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_PREPARE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_METADATA,
                    Player.COMMAND_GET_TIMELINE
                )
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
            androidAuto = isAndroidAutoConnected()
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
                            QueuePlayMode.MOST_LISTENED -> R.drawable.ic_session_most_listened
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
            val isAndroidAuto = AndroidAutoHost.isAndroidAutoController(controller)
            session.setAvailableCommands(
                controller,
                sessionCommands(access, isNotification, isAndroidAuto),
                playerCommands(access, isNotification, isAndroidAuto)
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
                    } else if (isAndroidAutoConnected()) {
                        coordinatorIfAvailable()?.flashSubtitle("Play mode: ${newMode.label}")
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
                    } else if (isAndroidAutoConnected()) {
                        coordinatorIfAvailable()?.flashSubtitle("Online artwork is off")
                    }
                    SessionResult(SessionError.ERROR_INVALID_STATE)
                } else if (requestedChannel != null && activeChannel != null && requestedChannel != activeChannel) {
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast("Station changed")
                    }
                    SessionResult(SessionError.ERROR_INVALID_STATE)
                } else {
                    val refreshed = coordinatorIfAvailable()?.refreshArtwork() == true
                    val message = if (refreshed) {
                        "Finding track art…"
                    } else {
                        "No track information for artwork"
                    }
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast(message)
                    } else if (isAndroidAutoConnected()) {
                        coordinatorIfAvailable()?.flashSubtitle(message)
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

        val willAddFavorite = when (action) {
            CMD_ID_STAR_ADD -> true
            CMD_ID_STAR_TOGGLE -> station.channelId !in preferences.starredIds
            else -> false
        }
        var targetStation = station
        if (willAddFavorite && stationCatalog.findById(station.channelId) == null) {
            discoverEntryForStation(station)?.let { entry ->
                stationCatalog.addDirectoryStation(entry)
                val persisted = stationCatalog.all()
                    .firstOrNull { it.streamUri == station.streamUri }
                if (persisted != null) {
                    targetStation = persisted
                    discoverStations = discoverStations.map { existing ->
                        if (existing.streamUri == persisted.streamUri) persisted else existing
                    }
                }
                if (BuildConfig.IS_AUTOMOTIVE) {
                    showFeedbackToast("Saved ${targetStation.title} to Favorites")
                }
            }
        }

        when (action) {
            CMD_ID_STAR_TOGGLE -> preferences.toggleStar(targetStation.channelId)
            CMD_ID_STAR_ADD -> {
                preferences.starredIds = preferences.starredIds + targetStation.channelId
                val currentOrder = preferences.presetOrder
                if (currentOrder.isNotEmpty() && targetStation.channelId !in currentOrder) {
                    preferences.presetOrder = currentOrder + targetStation.channelId
                }
            }
            CMD_ID_STAR_REMOVE ->
                preferences.starredIds = preferences.starredIds - targetStation.channelId
        }
        syncEmptyLibraryErrorState()
        publishBrowseChanges()
        scheduleQueueRefresh()
        refreshSessionCommands()
        if (isAndroidAutoConnected() && targetStation.channelId == currentStation()?.channelId) {
            val nowStarred = targetStation.channelId in preferences.starredIds
            coordinatorIfAvailable()?.flashSubtitle(
                if (nowStarred) "Added to Favorites" else "Removed from Favorites"
            )
        }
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
            add(ROUTE_DISCOVER)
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
        for ((browser, parents) in targets) {
            if (!controllerAccess(browser).controlPlayback) continue
            val browserTree = resolver(browser)
            val browserParams = LibraryParams.Builder().setExtras(browserTree.rootExtras()).build()
            for (parent in parents) {
                val count = browserTree.childCount(parent)
                session.notifyChildrenChanged(browser, parent, count, browserParams)
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun newLibraryCallback(): MediaLibrarySession.Callback =
        StreamingRadioLibraryCallback(
            host = object : StreamingRadioLibraryCallback.Host {
                override val isStopped: Boolean
                    get() = stopped
                override val catalog: StationCatalog?
                    get() = this@StreamingRadioService.catalog
                override val subscriptions: MutableMap<MediaSession.ControllerInfo, MutableSet<String>>
                    get() = this@StreamingRadioService.subscriptions

                override fun controllerAccess(
                    controller: MediaSession.ControllerInfo
                ): MediaControllerAccessPolicy.Access =
                    this@StreamingRadioService.controllerAccess(controller)

                override fun onControllerConnected(controller: MediaSession.ControllerInfo) =
                    this@StreamingRadioService.onControllerConnected(controller)

                override fun onControllerDisconnected(controller: MediaSession.ControllerInfo) =
                    this@StreamingRadioService.onControllerDisconnected(controller)

                override fun sessionCommands(
                    access: MediaControllerAccessPolicy.Access,
                    isNotification: Boolean,
                    isAndroidAuto: Boolean
                ): SessionCommands =
                    this@StreamingRadioService.sessionCommands(access, isNotification, isAndroidAuto)

                override fun playerCommands(
                    access: MediaControllerAccessPolicy.Access,
                    isNotification: Boolean,
                    isAndroidAuto: Boolean
                ): Player.Commands =
                    this@StreamingRadioService.playerCommands(access, isNotification, isAndroidAuto)

                override fun transportButtons(): List<CommandButton> =
                    this@StreamingRadioService.transportButtons()

                override fun customCommandAllowed(
                    access: MediaControllerAccessPolicy.Access,
                    action: String
                ): Boolean =
                    this@StreamingRadioService.customCommandAllowed(access, action)

                override fun dispatchCustomAction(action: String, args: Bundle): SessionResult =
                    this@StreamingRadioService.dispatchCustomAction(action, args)

                override fun resolver(
                    controller: MediaSession.ControllerInfo?
                ): BrowseTreeResolver =
                    this@StreamingRadioService.resolver(controller)

                override fun stationForMediaId(mediaId: String?): RadioStation? =
                    this@StreamingRadioService.stationForMediaId(mediaId)

                override fun searchStations(query: String): List<RadioStation> =
                    this@StreamingRadioService.searchStations(query)

                override fun ensureDiscoverLoaded() =
                    this@StreamingRadioService.ensureDiscoverLoaded()

                override fun loadDiscoverChildren(
                    browser: MediaSession.ControllerInfo,
                    page: Int,
                    pageSize: Int,
                    params: LibraryParams?
                ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
                    this@StreamingRadioService.loadDiscoverChildren(browser, page, pageSize, params)

                override fun navigateStationOrder(delta: Int): Boolean =
                    this@StreamingRadioService.navigateStationOrder(delta)

                override fun handleRemoteMediaButton(event: KeyEvent): Boolean =
                    (application as? StreamingRadioApp)?.handleRemoteMediaButton(event) == true

                override fun rememberArtworkPage(
                    browser: MediaSession.ControllerInfo,
                    parentId: String,
                    items: List<MediaItem>
                ) = this@StreamingRadioService.rememberArtworkPage(browser, parentId, items)

                override fun forgetArtworkPage(
                    browser: MediaSession.ControllerInfo,
                    parentId: String?
                ) = this@StreamingRadioService.forgetArtworkPage(browser, parentId)

                override fun resolveResumption(
                    isForPlayback: Boolean
                ): MediaSession.MediaItemsWithStartPosition =
                    this@StreamingRadioService.resolveResumption(isForPlayback)

                override fun resolveSelection(
                    mediaItems: List<MediaItem>,
                    startIndex: Int,
                    startPositionMs: Long,
                    controller: MediaSession.ControllerInfo?
                ): MediaSession.MediaItemsWithStartPosition =
                    this@StreamingRadioService.resolveSelection(
                        mediaItems,
                        startIndex,
                        startPositionMs,
                        controller
                    )
            },
            logTag = LOG_TAG
        )

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun primeInitialResumption(player: ExoPlayer) {
        if (stopped || player.mediaItemCount > 0 || !libraryDependenciesAvailable()) return
        val station = validStation(catalog?.preferredResumeStation()) ?: return
        val tree = resolver()
        val parent = activeQueueParent(tree)
        alignTraversal(parent)
        val resumption = selectionQueue(station, parent, C.TIME_UNSET)
        if (
            resumption.mediaItems.isEmpty() ||
            resumption.startIndex !in resumption.mediaItems.indices
        ) {
            return
        }
        player.setMediaItems(
            resumption.mediaItems,
            resumption.startIndex,
            resumption.startPositionMs
        )
        observedChannelId = station.channelId
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolveResumption(
        isForPlayback: Boolean = true
    ): MediaSession.MediaItemsWithStartPosition {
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
        val parent = if (isForPlayback) {
            activateCollection(resolver().activeParent())
        } else {
            resolver().activeParent()
        }
        return selectionQueue(station, parent, C.TIME_UNSET)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun resolveSelection(
        requests: List<MediaItem>,
        requestedIndex: Int,
        requestedPositionMs: Long,
        controller: MediaSession.ControllerInfo? = null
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
        val tree = resolver(controller)
        val canonicalId = tree.canonicalParent(request.mediaId)
        val voiceCollection = if (canonicalId.isBlank()) {
            request.requestMetadata.searchQuery?.takeIf { it.isNotBlank() }?.let { query ->
                matchCollectionVoiceQuery(query, tree)
            }
        } else {
            null
        }
        val collectionId = when {
            tree.isCollection(canonicalId) -> canonicalId
            voiceCollection != null -> voiceCollection
            else -> null
        }
        if (collectionId != null) {
            val parent = if (collectionId == ROUTE_CURRENT) {
                tree.activeParent()
            } else {
                collectionId
            }
            val members = tree.members(parent)
            val selected = members.firstOrNull { it.channelId == loadedChannel }
                ?: members.firstOrNull()
                ?: run {
                    if (BuildConfig.IS_AUTOMOTIVE) {
                        showFeedbackToast("${tree.label(parent)} has no stations")
                    } else if (isAndroidAutoConnected()) {
                        coordinatorIfAvailable()?.flashSubtitle("${tree.label(parent)} has no stations")
                    }
                    throw IllegalArgumentException("The collection is empty")
                }
            val activeParent = if (parent == ROUTE_DISCOVER) {
                alignTraversal(ROUTE_DISCOVER)
                requestStationArtwork()
                ROUTE_DISCOVER
            } else {
                activateCollection(parent)
            }
            return selectionQueue(selected, activeParent, C.TIME_UNSET)
        }

        val selected = stationForMediaId(canonicalId)
            ?: request.requestMetadata.searchQuery?.takeIf { it.isNotBlank() }?.let { query ->
                searchStations(query).firstOrNull()?.let(::validStation)
            }
            ?: if (canonicalId.isBlank() && request.requestMetadata.searchQuery.isNullOrBlank()) {
                validStation(catalog?.preferredResumeStation())
                    ?: validStation(discoverStations.firstOrNull())
            } else {
                null
            }
            ?: throw IllegalArgumentException("Unknown station")
        val clickedParent = RadioStation.extractScopeParent(request.mediaId)
            ?.let { tree.canonicalParent(it) }
            ?.takeIf { tree.isCollection(it) }
        val isDiscoverStation = clickedParent == ROUTE_DISCOVER ||
            (catalog?.findById(selected.channelId) == null &&
                discoverStations.any { it.channelId == selected.channelId })
        if (isDiscoverStation) {
            alignTraversal(ROUTE_DISCOVER)
            requestStationArtwork()
            return selectionQueue(selected, ROUTE_DISCOVER, requestedPositionMs)
        }
        val explicitSelection = request.mediaId.startsWith("$PHONE_SELECTION_PREFIX/") ||
            request.mediaId.startsWith("${PHONE_SELECTION_PREFIX}ch:") ||
            (AndroidAutoHost.isAndroidAutoController(controller) && clickedParent != null)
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
    private fun matchCollectionVoiceQuery(
        rawQuery: String,
        tree: BrowseTreeResolver
    ): String? {
        val query = rawQuery.trim().lowercase(java.util.Locale.ROOT)
        if (query.isEmpty()) return null
        when (query) {
            "favorites", "favorite", "my favorites", "starred", "starred stations" ->
                return ROUTE_STARRED.takeIf { tree.members(it).isNotEmpty() }
            "all stations", "all", "my stations", "library" ->
                return ROUTE_CATALOG.takeIf { tree.members(it).isNotEmpty() }
            "history", "recent", "recently played", "recent stations" ->
                return ROUTE_HISTORY.takeIf { tree.members(it).isNotEmpty() }
        }
        val stationCatalog = catalog ?: return null
        val playlists = stationCatalog.playlists()
        val exactPlaylist = playlists.firstOrNull { it.name.trim().equals(query, ignoreCase = true) }
            ?: playlists.firstOrNull { it.name.trim().lowercase(java.util.Locale.ROOT).contains(query) }
        if (exactPlaylist != null) {
            val address = "/playlist/${android.net.Uri.encode(exactPlaylist.id)}"
            if (tree.members(address).isNotEmpty()) return address
        }
        val categories = stationCatalog.categories()
        val matchingCategory = categories.firstOrNull { it.trim().equals(query, ignoreCase = true) }
        if (matchingCategory != null) {
            val address = ROUTE_CATEGORY_PREFIX + android.net.Uri.encode(matchingCategory)
            if (tree.members(address).isNotEmpty()) return address
        }
        return null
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
            retainedItem != null -> player!!.currentPosition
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
        discoverFetchDeferred?.cancel()
        discoverFetchDeferred = null
        artworkPageCoordinator.stop()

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
        discoverEntries = emptyList()
        discoverStations = emptyList()
        discoverLoadedAtMs = 0L
        discoverLoadFailed = false
        discoverLoaderForTest = null
        emptyLibraryErrorActive = false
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
        @Volatile
        internal var hasActiveAndroidAutoSession: Boolean = false

        const val ROUTE_HOME: String = "root"
        const val ROUTE_CURRENT: String = "browse/current"
        const val ROUTE_STARRED: String = "browse/starred"
        const val ROUTE_CATALOG: String = "browse/library"
        const val ROUTE_LISTS: String = "browse/lists"
        const val ROUTE_DISCOVER: String = "browse/discover"
        const val ROUTE_HISTORY: String = "browse/history"
        const val ROUTE_CATEGORIES: String = "browse/categories"
        const val ROUTE_CATEGORY_PREFIX: String = "browse/category/"

        const val EXTRA_INITIAL_SCREEN: String =
            "com.impostorlabs.streamingradio.automotive.INITIAL_SCREEN"
        const val SCREEN_BROWSE_DIRECTORY: String = "browse_directory"

        internal const val PHONE_SELECTION_PREFIX: String = "/phone-select"
        internal const val COLLECTION_PREFIX: String = "/collection"
        private const val LEGACY_CONTROLLER_PACKAGE: String =
            "android.media.session.MediaController"
        private const val BLUETOOTH_UID: Int = 1002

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
        private const val MAX_ANDROID_AUTO_QUEUE_ITEMS: Int = 100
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
        private const val DISCOVER_STATION_LIMIT: Int = 30
        private const val DISCOVER_FETCH_TIMEOUT_MS: Int = 5_000
        private const val DISCOVER_CACHE_TTL_MS: Long = 15 * 60_000L
        private const val REQUEST_CODE_BROWSE_DIRECTORY: Int = 401
        private const val BROWSE_DIRECTORY_ACTION_LABEL: String = "Browse directory"
        private const val EMPTY_LIBRARY_MESSAGE: String =
            "No stations added yet. Browse the public radio directory or add a playlist URL."
        private const val LOG_TAG: String = "StreamingRadioService"
    }
}
