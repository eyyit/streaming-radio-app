package com.impostorlabs.streamingradio.phone

import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.mediarouter.media.MediaRouter
import com.google.common.util.concurrent.ListenableFuture
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.impostorlabs.streamingradio.StreamingRadioApp
import com.impostorlabs.streamingradio.data.PlaybackDurationTracker
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.StreamingRadioService

@androidx.annotation.OptIn(UnstableApi::class)
class PhoneApp : StreamingRadioApp() {
    override fun handleRemoteMediaButton(event: android.view.KeyEvent): Boolean =
        PhoneCastRouting.get(this).mediaButton(event)

    override fun onCreate() {
        super.onCreate()
        if (PhoneProcessRestartActivity.isRestartProcess(this)) return
        PhoneCastGmsHealth.initialize(this)
        PhoneCastRouting.get(this)
    }
}

/** The single owner survives activity navigation and output-picker background events. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneCastRouting private constructor(private val context: Context) {
    val listeners: MutableSet<() -> Unit> = object : AbstractMutableSet<() -> Unit>() {
        private val entries = linkedSetOf<() -> Unit>()
        override val size: Int get() = entries.size
        override fun add(element: () -> Unit): Boolean = entries.add(element).also {
            if (it) onLocalDemandChanged()
        }
        override fun iterator(): MutableIterator<() -> Unit> {
            val delegate = entries.iterator()
            return object : MutableIterator<() -> Unit> {
                override fun hasNext(): Boolean = delegate.hasNext()
                override fun next(): () -> Unit = delegate.next()
                override fun remove() {
                    delegate.remove()
                    onLocalDemandChanged()
                }
            }
        }
        override fun clear() {
            if (entries.isEmpty()) return
            entries.clear()
            onLocalDemandChanged()
        }
    }
    private var local: MediaController? = null
    private var lastVerifiedSessionRef: java.lang.ref.WeakReference<CastSession>? = null
    private val lastVerifiedMemberIds = linkedSetOf<String>()
    private var lastVerboseSnapshotSig: String? = null
    private var localConnection: ListenableFuture<MediaController>? = null

    init {
        PhoneCastVerboseLog.init(context)
    }
    private var localRetryScheduled = false
    private var localRetryDelayMs = 1_000L
    private val localRetry = Runnable {
        localRetryScheduled = false
        syncLocalController()
    }
    private val prefs = AppPreferences(context)
    private val repo = StationCatalog.get(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeningTracker = PlaybackDurationTracker(
        onAccumulated = { stationId, deltaMs -> prefs.addListeningTimeMs(stationId, deltaMs) },
        nowMs = { android.os.SystemClock.elapsedRealtime() }
    )
    private var listeningCheckpointScheduled = false
    private val listeningCheckpoint = Runnable {
        listeningCheckpointScheduled = false
        updateCastListeningTime(checkpoint = true)
    }
    private val routingWork = SupervisorJob()
    private val routingScope = CoroutineScope(Dispatchers.Main.immediate + routingWork)
    private val castMetadataPoller = PhoneCastMetadataPoller(
        context = context,
        scope = routingScope,
        onMetadataUpdated = {
            if (controller.isCasting() && controller.pendingTargetStationId() == null) {
                controller.sendNowPlayingUpdate(nowPlayingPayload())
            }
            listeners.toList().forEach { it() }
        }
    )
    val controller = PhoneCastController(
        activity = context,
        localController = { local },
        currentStation = { local?.currentMediaItem?.mediaId?.let(repo::findByMediaId) },
        onMessage = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
        onPlaybackChanged = ::changed,
        handoffLease = { PhoneCastHandoffLease.connect(context) },
        nowPlayingSnapshot = ::nowPlayingPayload,
        stationById = repo::findById,
        isOnlineArtworkEnabled = { prefs.onlineArtworkEnabled },
        fallbackStation = ::currentStationForDisplay,
        prepareLocalForFormatProbe = { station ->
            val ctrl = local
            if (ctrl == null) null
            else runCatching {
                val parent = prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
                val mediaId = RadioStation.scopedMediaId(station.sessionItemId, parent)
                ctrl.playWhenReady = false
                ctrl.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId(mediaId).build())
                ctrl.prepare()
                mediaId
            }.getOrNull()
        }
    )
    private val native = PhoneCastNativeSession(
        context = context,
        ownsMedia = { controller.isCasting() },
        playing = { controller.isRemotePlaying() },
        toggle = { controller.toggleRemotePlayback() },
        ownsRemoteClient = { client -> client != null && controller.isOwnedRemoteMedia(client) },
        onDeviceChanged = {
            controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.DEVICE_OR_APP_CHANGED)
            changed()
        },
        onUserEndedCast = {
            cancelPendingPostRestartCast("userEndedCast")
            speakerCoordinator.interruptForSupersedingAction()
            controller.onUserEndedCast()
        }
    )
    private val artworkPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == AppPreferences.KEY_ONLINE_ARTWORK) {
            val refresh = Runnable {
                castMetadataPoller.clearArtworkIfDisabled()
                controller.sendNowPlayingUpdate(nowPlayingPayload())
                native.sync()
                listeners.toList().forEach { it() }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) refresh.run()
            else mainHandler.post(refresh)
        }
    }

    internal data class FullSpeakerSnapshot(
        val owned: Boolean,
        val session: CastSession?,
        val controllerId: String?,
        val state: PhoneCastSpeakerState.Snapshot,
        val selectableMr2Count: Int,
        val deselectableMr2Count: Int,
        val axDiscoveredCount: Int,
        val selectedAxId: String? = null
    )

    internal data class CachedDiscoveredRoute(
        val canonicalKey: String,
        val id: String,
        val name: String,
        val kind: PhoneCastSpeakerState.SpeakerKind,
        val subtitle: String?,
        val aliases: Set<String>
    )

    private val discoveredRouteCache = linkedMapOf<String, CachedDiscoveredRoute>()
    private val memberVolumeCache = mutableMapOf<String, Pair<Int, Int>>()
    private var lastGroupPurgeRefreshMs = 0L
    private var groupPurgeRefreshScheduled = false
    private val groupPurgeRefreshRunnable = Runnable {
        groupPurgeRefreshScheduled = false
        if (dialogObserverCount > 0 || coordinatorActiveDiscovery) {
            PhoneCastVerboseLog.log("Routing", "autoRefreshDiscovery reason=staticGroupsPurged")
            refreshDiscovery()
        }
    }

    internal fun rememberDiscoveredRoute(
        id: String,
        name: String,
        kind: PhoneCastSpeakerState.SpeakerKind,
        subtitle: String?,
        aliases: Set<String>
    ) {
        if (id.isBlank() || name.isBlank()) return
        if (id.endsWith("-groupRoute") || PhoneCastSpeakerState.isEphemeralDynamicGroupName(name)) return
        val key = PhoneCastSpeakerState.canonicalKey(id)
        if (key.isBlank()) return
        val cleanName = if (kind == PhoneCastSpeakerState.SpeakerKind.SPEAKER) {
            PhoneCastSpeakerState.cleanIndividualSpeakerName(name, discoveredRouteCache[key]?.name)
        } else {
            name.trim()
        }
        val prev = discoveredRouteCache[key]
        discoveredRouteCache[key] = CachedDiscoveredRoute(
            canonicalKey = key,
            id = id,
            name = cleanName,
            kind = kind,
            subtitle = subtitle?.takeIf { it.isNotBlank() } ?: prev?.subtitle,
            aliases = PhoneCastSpeakerState.normalizedAliases(id, (prev?.aliases.orEmpty() + aliases))
        )
    }

    internal fun cachedDiscoveredRoutes(): List<CachedDiscoveredRoute> = discoveredRouteCache.values.toList()

    internal fun cachedMemberVolume(routeId: String): Pair<Int, Int>? =
        memberVolumeCache[PhoneCastSpeakerState.canonicalKey(routeId)]

    private var dialogObserverCount = 0
    private var coordinatorActiveDiscovery = false
    private var activeScanCallbackRegistered = false
    private var mr2Bridge: Any? = null
    private var pendingPostRestartCast: PhoneCastGmsHealth.PendingPostRestartCast? = null
    private var pendingPostRestartRouteSelected = false
    private val pendingPostRestartTimeout = Runnable {
        val expired = pendingPostRestartCast ?: return@Runnable
        cancelPendingPostRestartCast("timeout")
        Toast.makeText(
            context,
            context.getString(com.impostorlabs.streamingradio.R.string.cast_chooser_err_connect_failed, expired.routeName),
            Toast.LENGTH_SHORT
        ).show()
    }

    private val activeScanCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
            val dyn = route.mediaRouteDescriptor?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            if (dyn) {
                PhoneDiagnosticLog.record(
                    "CastAX",
                    "routeAdded route=${PhoneDiagnosticLog.redactIdentity(route.id)} dynamicGroup=true selected=${route.isSelected}"
                )
            }
            onSpeakerEnvironmentUpdated()
        }
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
            val dyn = route.mediaRouteDescriptor?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            if (dyn) {
                PhoneDiagnosticLog.record(
                    "CastAX",
                    "routeRemoved route=${PhoneDiagnosticLog.redactIdentity(route.id)} dynamicGroup=true"
                )
            }
            onSpeakerEnvironmentUpdated()
        }
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = onSpeakerEnvironmentUpdated()
        override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = onSpeakerEnvironmentUpdated()
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            PhoneDiagnosticLog.record(
                "CastAX",
                "routeSelected route=${PhoneDiagnosticLog.redactIdentity(route.id)} reason=$reason"
            )
            onSpeakerEnvironmentUpdated()
        }
    }

    internal val speakerCoordinator: PhoneCastSpeakerCoordinator = PhoneCastSpeakerCoordinator(
        gateway = object : PhoneCastSpeakerCoordinator.Gateway {
            override fun readSnapshot(): PhoneCastSpeakerCoordinator.EnvironmentSnapshot {
                val full = readSpeakerSnapshot()
                val session = full.session
                val rawSession = controller.currentRawCastSession()
                val rawToken = rawSession?.let(System::identityHashCode) ?: 0
                val deviceId = runCatching { session?.castDevice?.deviceId }.getOrNull()
                return PhoneCastSpeakerCoordinator.EnvironmentSnapshot(
                    owned = full.owned,
                    sessionToken = System.identityHashCode(session),
                    deviceId = deviceId,
                    isRemotePlaying = controller.isRemotePlaying(),
                    controllerId = full.controllerId,
                    activeSpeakers = full.state.activeSpeakers,
                    addableSpeakers = full.state.addableSpeakers,
                    isMigrationTargetSession = controller.isConfirmedMigrationSession(session),
                    isIndividualMembershipKnown = full.state.isIndividualMembershipKnown,
                    rawCastSessionToken = rawToken,
                    endedCastSessionTokens = controller.endedSessionTokens(),
                    plannedMigrationActive = controller.hasActivePlannedMigration()
                )
            }

            override fun selectMr2Route(controllerId: String, routeId: String): Boolean {
                if (Build.VERSION.SDK_INT < 30) return false
                return (mr2Bridge as? SharedMr2Bridge)?.addSpeaker(controllerId, routeId) == true
            }

            override fun deselectMr2Route(controllerId: String, routeId: String): Boolean {
                if (Build.VERSION.SDK_INT < 30) return false
                return (mr2Bridge as? SharedMr2Bridge)?.removeSpeaker(controllerId, routeId) == true
            }

            override fun preparePlannedMigration(
                targetAliases: Set<String>,
                targetName: String,
                deadlineMs: Long
            ): Boolean {
                val prepared = controller.preparePlannedMigration(targetAliases, targetName, deadlineMs)
                updateCastListeningTime()
                return prepared
            }

            override fun cancelPlannedMigration() {
                controller.cancelPlannedMigration()
                updateCastListeningTime()
            }

            override fun selectAxRoute(routeId: String): Boolean = selectVerifiedAxRoute(routeId)

            override fun endCastForLocalHandoff(): Boolean =
                controller.endCastSessionWithGuard(true) {
                    CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true)
                }

            override fun startLocalPlayback(stationId: String): Boolean {
                val targetStation = repo.findById(stationId) ?: return false
                val player = local ?: return false
                val browseParent = prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
                val started = startLocalStationPlayback(targetStation, player, browseParent)
                if (started) {
                    speakerCoordinator.onLocalHandoffPlaybackUpdate(
                        isActuallyPlaying = runCatching { player.isPlaying }.getOrDefault(false),
                        playbackState = player.playbackState,
                        playWhenReady = player.playWhenReady,
                        hasError = player.playerError != null,
                        currentStationId = player.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
                    )
                }
                return started
            }

            override fun setActiveDiscoveryEnabled(enabled: Boolean) {
                coordinatorActiveDiscovery = enabled
                syncDiscoveryObservers()
            }

            override fun refreshDiscovery() {
                this@PhoneCastRouting.refreshDiscovery()
            }

            override fun onStateChanged() {
                onLocalDemandChanged()
                listeners.toList().forEach { it() }
            }

            override fun onUserNotice(message: String, isError: Boolean) {
                if (dialogObserverCount <= 0) {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        },
        scheduleDelayed = { delayMs, task ->
            val runnable = Runnable { task() }
            mainHandler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { mainHandler.removeCallbacks(runnable) }
            cancel
        }
    )

    private val routeCallback = object : MediaRouter.Callback() {
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
            native.sync()
            onSpeakerEnvironmentUpdated()
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            if (route.isSelected) {
                controller.reconcileCurrentSession(PhoneCastController.ReconcileTrigger.ROUTE_CHANGED)
                native.sync()
                onSpeakerEnvironmentUpdated()
            }
        }
    }
    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            controller.onLocalPlaybackChanged()
            val stationId = player.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
            speakerCoordinator.onLocalHandoffPlaybackUpdate(
                isActuallyPlaying = runCatching { player.isPlaying }.getOrDefault(false),
                playbackState = player.playbackState,
                playWhenReady = player.playWhenReady,
                hasError = player.playerError != null,
                currentStationId = stationId
            )
            syncLocalController()
        }
    }

    private fun onLocalDemandChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) syncLocalController()
        else mainHandler.post { syncLocalController() }
    }

    private fun needsLocalController(): Boolean =
        listeners.isNotEmpty() || dialogObserverCount > 0 || coordinatorActiveDiscovery ||
            pendingPostRestartCast != null ||
            controller.isCasting() || controller.currentRawCastSession() != null ||
            controller.pendingTargetStationId() != null ||
            controller.hasActivePlannedMigration() || speakerCoordinator.isBusy() ||
            LivePlaybackHub.snapshot().playbackRequested

    private fun releaseLocalController() {
        val connection = localConnection
        localConnection = null
        local?.removeListener(playerListener)
        local = null
        if (connection != null) MediaController.releaseFuture(connection)
    }

    private fun scheduleLocalRetry() {
        if (!needsLocalController() || localRetryScheduled) return
        localRetryScheduled = true
        mainHandler.postDelayed(localRetry, localRetryDelayMs)
        localRetryDelayMs = (localRetryDelayMs * 2).coerceAtMost(30_000L)
    }

    private fun syncLocalController() {
        if (!needsLocalController()) {
            mainHandler.removeCallbacks(localRetry)
            localRetryScheduled = false
            localRetryDelayMs = 1_000L
            releaseLocalController()
            return
        }
        if (localConnection != null || localRetryScheduled) return
        val pending = try {
            MediaController.Builder(
                context,
                SessionToken(context, ComponentName(context, StreamingRadioService::class.java))
            ).setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (local !== controller) return
                    releaseLocalController()
                    scheduleLocalRetry()
                }
            }).buildAsync()
        } catch (error: RuntimeException) {
            // Includes denied background service binding/start requests.
            android.util.Log.w("PhoneCastRouting", "Local session unavailable", error)
            scheduleLocalRetry()
            return
        }
        localConnection = pending
        pending.addListener({
            // releaseFuture already owns cleanup for an obsolete connection.
            if (localConnection !== pending) return@addListener
            if (!needsLocalController()) {
                releaseLocalController()
                return@addListener
            }
            try {
                val connected = pending.get()
                if (!connected.isConnected) {
                    releaseLocalController()
                    scheduleLocalRetry()
                    return@addListener
                }
                local = connected
                connected.addListener(playerListener)
                localRetryDelayMs = 1_000L
                controller.onLocalPlaybackChanged()
                listeners.toList().forEach { it() }
            } catch (error: Exception) {
                releaseLocalController()
                android.util.Log.w("PhoneCastRouting", "Local session unavailable", error)
                scheduleLocalRetry()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    init {
        prefs.observeChanges(artworkPreferenceListener)
        runCatching {
            val castCtx = CastContext.getSharedInstance(context)
            PhoneCastGmsHealth.markCastContextInitialized()
            val selector = castCtx.mergedSelector
            if (selector != null) {
                MediaRouter.getInstance(context).addCallback(selector, routeCallback)
            }
        }
        routingScope.launch {
            LivePlaybackHub.session.collect {
                syncLocalController()
                if (controller.isAwaitingFormat()) {
                    controller.onLocalPlaybackChanged()
                }
                if (controller.isCasting()) {
                    controller.sendNowPlayingUpdate(nowPlayingPayload())
                }
            }
        }
        controller.onStart()
        syncLocalController()
        PhoneCastGmsHealth.consumePendingCastRequest(context)?.let { pending ->
            beginPendingPostRestartCast(pending)
        }
    }

    internal fun beginPendingPostRestartCast(pending: PhoneCastGmsHealth.PendingPostRestartCast) {
        cancelPendingPostRestartCast("replaced")
        pendingPostRestartCast = pending
        pendingPostRestartRouteSelected = false
        PhoneDiagnosticLog.record(
            "CastGms",
            "resumingPendingCast route=${PhoneDiagnosticLog.redactIdentity(pending.routeId)} " +
                "station=${pending.stationId} wasPlaying=${pending.wasPlaying}"
        )
        syncDiscoveryObservers()
        mainHandler.postDelayed(pendingPostRestartTimeout, POST_RESTART_CAST_TIMEOUT_MS)
        advancePendingPostRestartCast()
    }

    internal fun cancelPendingPostRestartCast(reason: String) {
        val hadPending = pendingPostRestartCast != null
        mainHandler.removeCallbacks(pendingPostRestartTimeout)
        pendingPostRestartCast = null
        pendingPostRestartRouteSelected = false
        if (hadPending) {
            PhoneDiagnosticLog.record("CastGms", "postRestartCleared reason=$reason")
            syncDiscoveryObservers()
        }
    }

    internal fun hasPendingPostRestartCast(): Boolean = pendingPostRestartCast != null

    internal fun currentStationIdForRestart(): String? =
        controller.activeLoadedStationId()
            ?: LivePlaybackHub.snapshot().activeChannelId
            ?: local?.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)

    internal fun stopLocalPlaybackForRestart() {
        runCatching {
            local?.playWhenReady = false
            local?.stop()
        }
        runCatching {
            context.stopService(Intent(context, StreamingRadioService::class.java))
        }
    }

    private fun advancePendingPostRestartCast() {
        val pending = pendingPostRestartCast ?: return
        val rawSession = controller.currentRawCastSession()
        if (rawSession != null && rawSession.isConnected) {
            mainHandler.removeCallbacks(pendingPostRestartTimeout)
            pendingPostRestartCast = null
            pendingPostRestartRouteSelected = false
            syncDiscoveryObservers()
            PhoneDiagnosticLog.record(
                "CastGms",
                "postRestartConnected station=${pending.stationId} wasPlaying=${pending.wasPlaying}"
            )
            if (pending.wasPlaying && !pending.stationId.isNullOrBlank() && !controller.isCasting()) {
                controller.onExplicitStationSelection(pending.stationId, wantPlay = true)
            }
            return
        }
        if (pendingPostRestartRouteSelected) return
        val matched = findPendingPostRestartRoute(pending) ?: return
        pendingPostRestartRouteSelected = true
        PhoneDiagnosticLog.record(
            "CastGms",
            "postRestartSelectRoute route=${PhoneDiagnosticLog.redactIdentity(matched.id)}"
        )
        runCatching { matched.select() }.onFailure {
            pendingPostRestartRouteSelected = false
        }
    }

    private fun findPendingPostRestartRoute(
        pending: PhoneCastGmsHealth.PendingPostRestartCast
    ): MediaRouter.RouteInfo? = runCatching {
        val router = MediaRouter.getInstance(context)
        val selector = CastContext.getSharedInstance(context).mergedSelector ?: return null
        val eligible = router.routes.filter {
            !it.isDefault && it.isEnabled && it.matchesSelector(selector)
        }
        eligible.firstOrNull { it.id == pending.routeId }
            ?: pending.canonicalKey.takeIf { it.isNotBlank() }?.let { key ->
                eligible.filter { PhoneCastSpeakerState.canonicalKey(it.id) == key }.singleOrNull()
            }
            ?: pending.routeName.trim().takeIf { it.isNotBlank() }?.let { name ->
                eligible.filter { it.name.trim().equals(name, ignoreCase = true) }.singleOrNull()
            }
    }.getOrNull()

    internal fun registerSpeakerDialogObserver() {
        dialogObserverCount += 1
        syncDiscoveryObservers()
    }

    internal fun unregisterSpeakerDialogObserver() {
        dialogObserverCount = (dialogObserverCount - 1).coerceAtLeast(0)
        syncDiscoveryObservers()
    }

    internal fun refreshDiscovery() {
        runCatching {
            val selector = CastContext.getSharedInstance(context).mergedSelector
            if (selector != null) {
                val router = MediaRouter.getInstance(context)
                if (activeScanCallbackRegistered) {
                    router.removeCallback(activeScanCallback)
                }
                router.addCallback(selector, activeScanCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
                activeScanCallbackRegistered = true
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { (mr2Bridge as? SharedMr2Bridge)?.refreshDiscovery() }
        }
    }

    private fun syncDiscoveryObservers() {
        syncLocalController()
        val needDiscovery = dialogObserverCount > 0 || coordinatorActiveDiscovery || pendingPostRestartCast != null
        if (needDiscovery) {
            if (!activeScanCallbackRegistered) {
                runCatching {
                    val selector = CastContext.getSharedInstance(context).mergedSelector
                    if (selector != null) {
                        MediaRouter.getInstance(context).addCallback(
                            selector, activeScanCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN
                        )
                        activeScanCallbackRegistered = true
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && mr2Bridge == null) {
                runCatching {
                    val bridge = SharedMr2Bridge(context) { onSpeakerEnvironmentUpdated() }
                    bridge.start()
                    mr2Bridge = bridge
                }
            }
        } else {
            if (activeScanCallbackRegistered) {
                runCatching { MediaRouter.getInstance(context).removeCallback(activeScanCallback) }
                activeScanCallbackRegistered = false
            }
            if (Build.VERSION.SDK_INT >= 30) {
                runCatching { (mr2Bridge as? SharedMr2Bridge)?.stop() }
            }
            mr2Bridge = null
        }
    }

    private fun onSpeakerEnvironmentUpdated() {
        advancePendingPostRestartCast()
        speakerCoordinator.onEnvironmentChanged()
        listeners.toList().forEach { it() }
    }

    private fun currentOwnedSession(): CastSession? = runCatching {
        val session = CastContext.getSharedInstance(context).sessionManager.currentCastSession ?: return null
        val remote = session.remoteMediaClient ?: return null
        val state = remote.mediaStatus?.playerState
        val owns = PhoneCastPolicy.ownsRemoteMedia(remote.mediaInfo?.customData?.optString("app")) ||
            controller.isOwnedRemoteMedia(remote)
        val statusConfirmed = remote.mediaStatus != null ||
            controller.isSessionStatusConfirmed(session, remote)
        val statusFailed = controller.isSessionStatusFailed(session, remote)
        val activeOwned = owns && state in listOf(
            MediaStatus.PLAYER_STATE_PLAYING,
            MediaStatus.PLAYER_STATE_PAUSED,
            MediaStatus.PLAYER_STATE_BUFFERING,
            MediaStatus.PLAYER_STATE_LOADING
        )
        val idleOwned = (owns && state == MediaStatus.PLAYER_STATE_IDLE) ||
            (statusConfirmed && !statusFailed && remote.mediaInfo == null && !remote.hasMediaSession())
        session.takeIf {
            it.isConnected &&
                (activeOwned || idleOwned) &&
                it.volume.isFinite()
        }
    }.getOrNull()

    internal fun readSpeakerSnapshot(
        explicitSession: CastSession? = null,
        explicitOwned: Boolean? = null
    ): FullSpeakerSnapshot {
        val session = explicitSession ?: currentOwnedSession()
        val owned = explicitOwned ?: (session != null)
        val rawSession = session ?: controller.currentRawCastSession()
        if (rawSession == null || lastVerifiedSessionRef?.get() !== rawSession) {
            lastVerifiedSessionRef = rawSession?.let { java.lang.ref.WeakReference(it) }
            lastVerifiedMemberIds.clear()
        }
        val deviceId = runCatching { (session ?: rawSession)?.castDevice?.deviceId }.getOrNull()
        val deviceName = runCatching { (session ?: rawSession)?.castDevice?.friendlyName }.getOrNull()
        val discoveredAx = mutableListOf<PhoneCastSpeakerState.RouteRecord>()
        val verifiedAxMemberIds = linkedSetOf<String>()
        var selectedAxId: String? = null
        runCatching {
            val router = MediaRouter.getInstance(context)
            val selector = runCatching { CastContext.getSharedInstance(context).mergedSelector }.getOrNull()
            val selected = router.selectedRoute
            if (!selected.isDefault) {
                selectedAxId = selected.id
                val verifiedSelectedCast = (owned || rawSession != null) &&
                    selector != null && selected.matchesSelector(selector)
                if (verifiedSelectedCast) {
                    verifiedAxMemberIds.add(selected.id)
                    selected.mediaRouteDescriptor?.deduplicationIds?.forEach { dupId ->
                        if (dupId.isNotBlank()) verifiedAxMemberIds.add(dupId)
                    }
                    selected.mediaRouteDescriptor?.asBundle()?.getStringArrayList("groupMemberIds")?.forEach { memberId ->
                        if (!memberId.isNullOrBlank()) verifiedAxMemberIds.add(memberId)
                    }
                }
            }
            if (owned && rawSession != null && lastVerifiedSessionRef?.get() === rawSession) {
                if (!deviceId.isNullOrBlank()) lastVerifiedMemberIds.add(deviceId)
                verifiedAxMemberIds.forEach { id ->
                    if (id.isNotBlank() && !id.endsWith("-groupRoute")) {
                        lastVerifiedMemberIds.add(id)
                    }
                }
            }
            if ((owned || rawSession != null) && lastVerifiedSessionRef?.get() === rawSession) {
                verifiedAxMemberIds.addAll(lastVerifiedMemberIds)
            }
            router.routes.forEach { route ->
                if (!route.isDefault && route.isEnabled &&
                    (selector != null && route.matchesSelector(selector))
                ) {
                    discoveredAx.add(axRouteToRecord(route, isSelected = route.id == selectedAxId))
                }
            }
        }

        var activeMr2ControllerId: String? = null
        var selectedMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()
        var deselectableIds = emptySet<String>()
        var selectableMr2 = emptyList<PhoneCastSpeakerState.RouteRecord>()
        if (Build.VERSION.SDK_INT >= 30) {
            (mr2Bridge as? SharedMr2Bridge)?.snapshot(deviceId, verifiedAxMemberIds)?.let { snap ->
                activeMr2ControllerId = snap.controllerId
                selectedMr2 = snap.selected
                deselectableIds = snap.deselectableIds
                selectableMr2 = snap.selectable
                if (owned && rawSession != null && lastVerifiedSessionRef?.get() === rawSession) {
                    snap.selected.forEach { rec ->
                        if (rec.id.isNotBlank()) lastVerifiedMemberIds.add(rec.id)
                    }
                }
            }
        }
        val state = PhoneCastSpeakerState.build(
            selectedMr2 = selectedMr2,
            deselectableIds = deselectableIds,
            selectableMr2 = selectableMr2,
            discoveredAx = discoveredAx,
            selectedAxId = selectedAxId,
            fallbackActiveName = deviceName,
            fallbackActiveId = deviceId
        )
        discoveredAx.forEach { rec ->
            if (!PhoneCastSpeakerState.isEphemeralDynamicGroupRoute(rec)) {
                rememberDiscoveredRoute(rec.id, rec.name, rec.kind, rec.subtitle, rec.aliases)
            }
        }
        state.activeSpeakers.forEach { sp ->
            if (sp.kind != PhoneCastSpeakerState.SpeakerKind.GROUP || !PhoneCastSpeakerState.isEphemeralDynamicGroupName(sp.name)) {
                rememberDiscoveredRoute(sp.id, sp.name, sp.kind, sp.subtitle, sp.aliases)
            }
            val volMax = if (sp.writableAxRouteId != null && sp.writableVolumeMax > 0) sp.writableVolumeMax else sp.volumeMax
            if (sp.volume != null && volMax > 0) {
                memberVolumeCache[PhoneCastSpeakerState.canonicalKey(sp.id)] = sp.volume to volMax
            }
        }
        state.addableSpeakers.forEach { avail ->
            rememberDiscoveredRoute(avail.id, avail.name, avail.kind, avail.subtitle, avail.aliases)
        }
        state.switchableSpeakers.forEach { sw ->
            rememberDiscoveredRoute(sw.id, sw.name, sw.kind, sw.subtitle, sw.aliases)
        }
        val cachedHasGroups = discoveredRouteCache.values.any { it.kind == PhoneCastSpeakerState.SpeakerKind.GROUP }
        val liveHasGroups = discoveredAx.any {
            it.kind == PhoneCastSpeakerState.SpeakerKind.GROUP && !PhoneCastSpeakerState.isEphemeralDynamicGroupRoute(it)
        }
        if (cachedHasGroups && !liveHasGroups && dialogObserverCount > 0 && !groupPurgeRefreshScheduled) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastGroupPurgeRefreshMs >= GROUP_PURGE_REFRESH_THROTTLE_MS) {
                lastGroupPurgeRefreshMs = now
                groupPurgeRefreshScheduled = true
                mainHandler.postDelayed(groupPurgeRefreshRunnable, GROUP_PURGE_REFRESH_DELAY_MS)
            }
        }
        val result = FullSpeakerSnapshot(
            owned = owned,
            session = session,
            controllerId = activeMr2ControllerId,
            state = state,
            selectableMr2Count = selectableMr2.size,
            deselectableMr2Count = deselectableIds.size,
            axDiscoveredCount = discoveredAx.size,
            selectedAxId = selectedAxId
        )
        val activeDesc = state.activeSpeakers.joinToString(",") {
            "${it.name}(${PhoneCastSpeakerState.canonicalKey(it.id).take(8)},desel=${it.canDeselect},vol=${it.volume}/${it.volumeMax})"
        }
        val addableDesc = state.addableSpeakers.joinToString(",") {
            "${it.name}(${PhoneCastSpeakerState.canonicalKey(it.id).take(8)})"
        }
        val switchDesc = state.switchableSpeakers.joinToString(",") {
            "${it.name}[${it.kind.name.first()}]"
        }
        val sig = "owned=$owned dev=$deviceName(${deviceId?.take(8)}) ctrl=${activeMr2ControllerId?.takeLast(12)} " +
            "axSel=${selectedAxId?.substringAfterLast(':')?.take(10)} " +
            "active=[$activeDesc] addable=[$addableDesc] switch=[$switchDesc]"
        if (sig != lastVerboseSnapshotSig) {
            lastVerboseSnapshotSig = sig
            PhoneCastVerboseLog.log("Snapshot", sig)
        }
        return result
    }

    internal fun selectVerifiedAxRoute(routeId: String): Boolean = runCatching {
        val router = MediaRouter.getInstance(context)
        val selector = CastContext.getSharedInstance(context).mergedSelector ?: return false
        val targetKey = PhoneCastSpeakerState.canonicalKey(routeId)
        val eligible = router.routes.filter {
            !it.isDefault && it.isEnabled && it.matchesSelector(selector)
        }
        val exactMatches = eligible.filter { it.id == routeId }
        val target = exactMatches.singleOrNull()
            ?: eligible.filter { PhoneCastSpeakerState.canonicalKey(it.id) == targetKey }.singleOrNull()
        if (target == null) {
            refreshDiscovery()
            return false
        }
        PhoneDiagnosticLog.record("CastSpeakers", "switchTo=${PhoneDiagnosticLog.redactIdentity(target.id)}")
        PhoneCastVerboseLog.log("Routing", "selectVerifiedAxRoute name='${target.name}' id=${target.id}")
        target.select()
        true
    }.getOrDefault(false)

    internal fun setVerifiedMemberVolume(
        controllerId: String?,
        memberRouteId: String,
        writableAxRouteId: String,
        value: Int
    ): Boolean = runCatching {
        val router = MediaRouter.getInstance(context)
        val selector = CastContext.getSharedInstance(context).mergedSelector ?: return false
        val selected = router.selectedRoute
        if (selected.isDefault) return false
        val isVerifiedActive = selected.id == writableAxRouteId ||
            (Build.VERSION.SDK_INT >= 30 && controllerId != null &&
                (mr2Bridge as? SharedMr2Bridge)?.hasSelectedRoute(controllerId, memberRouteId) == true)
        if (!isVerifiedActive) return false
        val target = router.routes.filter { route ->
            !route.isDefault && route.isEnabled && route.matchesSelector(selector) &&
                route.id == writableAxRouteId &&
                route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE &&
                route.volumeMax > 0
        }.singleOrNull() ?: return false
        val clamped = value.coerceIn(0, target.volumeMax)
        target.requestSetVolume(clamped)
        true
    }.getOrDefault(false)

    internal fun activeCastMetadata(stationId: String?): PhoneCastMetadataPoller.CastPolledMetadata? {
        if (stationId.isNullOrBlank()) return null
        if (!controller.isCasting() || controller.pendingTargetStationId() != null) return null
        return castMetadataPoller.snapshotFor(stationId, controller.activeLoadedUri())
    }

    internal fun activeCastQuality(stationId: String?): String? {
        if (stationId.isNullOrBlank()) return null
        if (!controller.isCasting() || controller.pendingTargetStationId() != null) return null
        val loadedUri = controller.activeLoadedUri()
        castMetadataPoller.snapshotFor(stationId, loadedUri)?.qualityLabel?.let { return it }
        val station = repo.findById(stationId) ?: return null
        val variant = loadedUri?.let { u -> station.availableFeeds().firstOrNull { it.endpointUrl == u } }
        return PhoneCastMetadataPoller.formatQuality(
            PhoneCastMetadataPoller.codecFromContentType(
                loadedUri?.let { PhoneCastPolicy.contentType(it, variant?.descriptor.orEmpty()) }
            ),
            variant?.bitrateKbps ?: 0
        )
    }

    private fun nowPlayingPayload(): PhoneCastController.NowPlayingCastPayload? {
        val session = LivePlaybackHub.snapshot()
        val stationId = controller.activeLoadedStationId()
            ?: session.activeChannelId
            ?: local?.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
            ?: return null
        val station = repo.findById(stationId) ?: return null
        val loadedUri = controller.activeLoadedUri()
        val polled = castMetadataPoller.snapshotFor(station.channelId, loadedUri)
        val busMatchesStation = session.activeChannelId == station.channelId &&
            (loadedUri == null || local?.currentMediaItem?.localConfiguration?.uri?.toString() == loadedUri)
        val announcementCleared = polled?.announcementExplicitlyCleared == true
        val polledTrack = polled?.announcement
        val busTrack = if (busMatchesStation && !announcementCleared) {
            session.announcement.takeUnless { session.isTuning }
        } else null
        val busMatchesPolledTrack = busMatchesStation && !announcementCleared &&
            (polledTrack == null || (busTrack != null && busTrack.rawText == polledTrack.rawText))
        val activeAnnouncement = if (announcementCleared) null else polledTrack ?: busTrack
        val activeRecordingMeta = when {
            announcementCleared -> null
            polledTrack != null ->
                polled.recordingMeta ?: if (busMatchesPolledTrack) session.recordingMeta else null
            busMatchesStation -> session.recordingMeta
            else -> null
        }
        val text = SessionMetadataComposer.formatTrackLines(
            activeAnnouncement, activeRecordingMeta, showReleaseYear = false
        )
        val onlineArt = prefs.onlineArtworkEnabled
        val explicitlyCleared = !onlineArt || polled?.artworkExplicitlyCleared == true
        val artworkUrl = if (explicitlyCleared) null else listOfNotNull(
            polled?.artworkUri,
            activeRecordingMeta?.coverUrl,
            if (busMatchesPolledTrack) session.artworkUri else null,
            station.artworkLink
        ).firstOrNull { it.trim().startsWith("https://", ignoreCase = true) }
        val subtitle = listOfNotNull(
            activeRecordingMeta?.releaseTitle?.takeIf { it.isNotBlank() },
            activeRecordingMeta?.releaseYear
                ?.takeIf { prefs.showReleaseYear && it in 1900..2100 }
                ?.toString()
        ).joinToString(" • ").ifBlank { null }
        val variant = loadedUri?.let { u -> station.availableFeeds().firstOrNull { it.endpointUrl == u } }
        val streamQuality = polled?.qualityLabel
            ?: PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType(
                    loadedUri?.let { PhoneCastPolicy.contentType(it, variant?.descriptor.orEmpty()) }
                ),
                variant?.bitrateKbps ?: 0
            )
            ?: if (busMatchesStation) session.audioSpecs?.technicalDetail()?.takeIf { it.isNotBlank() } else null
        return PhoneCastController.NowPlayingCastPayload(
            stationId = station.channelId,
            stationName = station.title,
            title = text.headline.ifBlank { station.title },
            artist = text.detail.ifBlank { station.category.ifBlank { null } },
            subtitle = subtitle,
            artworkUrl = artworkUrl,
            streamQuality = streamQuality,
            artworkExplicitlyCleared = explicitlyCleared
        )
    }

    private fun updateCastListeningTime(checkpoint: Boolean = false) {
        val stationId = controller.confirmedPlayingStationId()
        listeningTracker.update(stationId)
        if (stationId == null) {
            mainHandler.removeCallbacks(listeningCheckpoint)
            listeningCheckpointScheduled = false
            return
        }
        if (checkpoint) listeningTracker.checkpoint()
        if (!listeningCheckpointScheduled) {
            listeningCheckpointScheduled = true
            mainHandler.postDelayed(listeningCheckpoint, LISTENING_CHECKPOINT_MS)
        }
    }

    private fun changed() {
        syncLocalController()
        updateCastListeningTime()
        native.sync()
        val hasSettledMedia = controller.isCasting() && controller.pendingTargetStationId() == null
        val castingAndPlaying = hasSettledMedia && controller.isRemotePlaying()
        val castStation = if (controller.isCasting()) {
            controller.activeLoadedStationId()?.let(repo::findById)
        } else null
        val trustedCastUri = castStation?.let { station ->
            val candidate = controller.activeLoadedUri()
            val approved = buildSet {
                add(station.streamUri)
                station.availableFeeds().forEach { add(it.endpointUrl) }
            }
            candidate?.takeIf { it in approved } ?: station.streamUri
        }
        castMetadataPoller.sync(
            castingAndPlaying && trustedCastUri != null,
            castStation,
            trustedCastUri,
            retainMetadataWhenInactive = hasSettledMedia && trustedCastUri != null
        )
        if (hasSettledMedia) {
            controller.sendNowPlayingUpdate(nowPlayingPayload())
        }
        advancePendingPostRestartCast()
        speakerCoordinator.onEnvironmentChanged()
        listeners.toList().forEach { it() }
    }

    fun notification(): Notification = native.notification()
    internal fun nowPlayingSummary(): PhoneCastController.NowPlayingCastPayload? = nowPlayingPayload()

    internal fun isLocalPlaying(): Boolean {
        val player = local
        if (player != null) {
            return runCatching { player.playWhenReady || player.isPlaying }.getOrDefault(false)
        }
        return LivePlaybackHub.snapshot().playbackRequested
    }

    internal fun toggleLocalPlayback(): Boolean {
        val player = local ?: return false
        return runCatching {
            if (player.playWhenReady || player.isPlaying) {
                player.pause()
                true
            } else {
                val stationId = player.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
                    ?: LivePlaybackHub.snapshot().activeChannelId
                    ?: prefs.historyIds.firstOrNull()
                    ?: repo.all().firstOrNull()?.channelId
                    ?: return false
                val target = repo.findById(stationId) ?: return false
                val browseParent = prefs.activeBrowseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
                startLocalStationPlayback(target, player, browseParent)
            }
        }.getOrDefault(false)
    }

    internal fun currentStationForDisplay(): RadioStation? {
        val id = controller.activeLoadedStationId()
            ?: LivePlaybackHub.snapshot().activeChannelId
            ?: local?.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
            ?: prefs.historyIds.firstOrNull()
            ?: repo.all().firstOrNull()?.channelId
        return id?.let(repo::findById)
    }

    internal fun playLocallyFromCast(): Boolean {
        val targetStationId = displaySnapshot()?.stationId ?: controller.activeLoadedStationId()
        val targetStation = targetStationId?.let(repo::findById) ?: return false
        syncLocalController()
        if (local == null) return false
        return speakerCoordinator.requestLocalHandoff(targetStation.channelId, targetStation.title)
    }

    internal fun displaySnapshot(): PhoneCastNativeSession.DisplaySnapshot? {
        val snapshot = native.displaySnapshot() ?: return null
        val pendingId = controller.pendingTargetStationId() ?: return snapshot
        if (pendingId == snapshot.stationId) return snapshot
        val pendingStation = repo.findById(pendingId)
        return snapshot.copy(
            title = pendingStation?.title ?: snapshot.title,
            stationId = pendingId
        )
    }

    fun action(value: String?) = native.action(value)
    fun mediaButton(event: android.view.KeyEvent): Boolean = native.mediaButton(event)

    @RequiresApi(30)
    private class SharedMr2Bridge(context: Context, private val onChanged: () -> Unit) {
        data class Mr2Snapshot(
            val controllerId: String,
            val selected: List<PhoneCastSpeakerState.RouteRecord>,
            val deselectableIds: Set<String>,
            val selectable: List<PhoneCastSpeakerState.RouteRecord>
        )

        private val router = MediaRouter2.getInstance(context)
        private val executor = ContextCompat.getMainExecutor(context)
        private var lastLoggedControllerSig: String? = null
        private val routeCallback = object : MediaRouter2.RouteCallback() {
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesAdded(routes: List<MediaRoute2Info>) = onChanged()
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesRemoved(routes: List<MediaRoute2Info>) = onChanged()
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onRoutesChanged(routes: List<MediaRoute2Info>) = onChanged()
            override fun onRoutesUpdated(routes: List<MediaRoute2Info>) = onChanged()
        }
        private val controllerCallback = object : MediaRouter2.ControllerCallback() {
            override fun onControllerUpdated(controller: MediaRouter2.RoutingController) {
                logControllerState("onControllerUpdated", controller)
                onChanged()
            }
        }
        private val transferCallback = object : MediaRouter2.TransferCallback() {
            override fun onTransfer(
                oldController: MediaRouter2.RoutingController,
                newController: MediaRouter2.RoutingController
            ) {
                val sel = PhoneDiagnosticLog.redactIdList(newController.selectedRoutes.map(MediaRoute2Info::getId))
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onTransfer oldController=${PhoneDiagnosticLog.redactIdentity(oldController.id)} " +
                        "newController=${PhoneDiagnosticLog.redactIdentity(newController.id)} selected=$sel"
                )
                PhoneCastVerboseLog.log(
                    "MR2",
                    "onTransfer old=${oldController.id} new=${newController.id} " +
                        "selected=[${newController.selectedRoutes.joinToString(",") { "${it.name}(${it.id.substringAfterLast(':').take(10)})" }}] " +
                        "selectable=[${newController.selectableRoutes.joinToString(",") { "${it.name}(${it.id.substringAfterLast(':').take(10)})" }}]"
                )
                lastLoggedControllerSig = null
                onChanged()
            }

            override fun onTransferFailure(requestedRoute: MediaRoute2Info) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onTransferFailure route=${PhoneDiagnosticLog.redactIdentity(requestedRoute.id)}"
                )
                PhoneCastVerboseLog.log("MR2", "onTransferFailure name='${requestedRoute.name}' id=${requestedRoute.id}")
                onChanged()
            }

            override fun onStop(controller: MediaRouter2.RoutingController) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "onStop stoppedController=${PhoneDiagnosticLog.redactIdentity(controller.id)}"
                )
                PhoneCastVerboseLog.log("MR2", "onStop controller=${controller.id}")
                lastLoggedControllerSig = null
                onChanged()
            }
        }

        private fun logControllerState(event: String, ctrl: MediaRouter2.RoutingController) {
            if (ctrl.isReleased || ctrl.selectedRoutes.all(MediaRoute2Info::isSystemRoute)) return
            val selIds = ctrl.selectedRoutes.map(MediaRoute2Info::getId)
            val deselIds = ctrl.deselectableRoutes.map(MediaRoute2Info::getId)
            val selCount = ctrl.selectableRoutes.size
            val sig = "${ctrl.id}|${selIds.joinToString(",")}|${deselIds.joinToString(",")}|$selCount"
            if (sig == lastLoggedControllerSig) return
            lastLoggedControllerSig = sig
            PhoneDiagnosticLog.record(
                "MR2",
                "$event controller=${PhoneDiagnosticLog.redactIdentity(ctrl.id)} selected=${PhoneDiagnosticLog.redactIdList(selIds)} " +
                    "deselectable=${PhoneDiagnosticLog.redactIdList(deselIds)} selectableCount=$selCount"
            )
            PhoneCastVerboseLog.log(
                "MR2",
                "$event ctrl=${ctrl.id} " +
                    "selected=[${ctrl.selectedRoutes.joinToString(",") { "${it.name}(${it.id.substringAfterLast(':').take(10)},vol=${it.volume}/${it.volumeMax})" }}] " +
                    "deselectable=[${ctrl.deselectableRoutes.joinToString(",") { it.name.toString() }}] " +
                    "selectable=[${ctrl.selectableRoutes.joinToString(",") { it.name.toString() }}]"
            )
        }

        fun start() {
            val pref = RouteDiscoveryPreference.Builder(
                listOf("com.google.android.gms.cast.CATEGORY_CAST/${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}"),
                true
            ).build()
            router.registerRouteCallback(executor, routeCallback, pref)
            router.registerControllerCallback(executor, controllerCallback)
            router.registerTransferCallback(executor, transferCallback)
        }

        fun refreshDiscovery() {
            val features = listOf("com.google.android.gms.cast.CATEGORY_CAST/${PhoneCastOptionsProvider.RECEIVER_APPLICATION_ID}")
            val passive = RouteDiscoveryPreference.Builder(features, false).build()
            val active = RouteDiscoveryPreference.Builder(features, true).build()
            runCatching {
                router.registerRouteCallback(executor, routeCallback, passive)
                router.registerRouteCallback(executor, routeCallback, active)
            }
        }

        fun stop() {
            runCatching { router.unregisterRouteCallback(routeCallback) }
            runCatching { router.unregisterControllerCallback(controllerCallback) }
            runCatching { router.unregisterTransferCallback(transferCallback) }
            lastLoggedControllerSig = null
        }

        private fun activeController(
            deviceId: String?,
            verifiedAxMemberIds: Set<String>
        ): MediaRouter2.RoutingController? {
            val nonSystem = router.controllers.filterNot {
                it.isReleased || it.selectedRoutes.all(MediaRoute2Info::isSystemRoute)
            }
            if (nonSystem.isEmpty()) return null
            val candidates = nonSystem.map { ctrl ->
                val hasCastFeat = ctrl.selectedRoutes.any { route ->
                    route.features.any { it.startsWith("com.google.android.gms.cast.CATEGORY_CAST") }
                }
                PhoneCastSpeakerState.Mr2ControllerCandidate(
                    controllerId = ctrl.id,
                    selectedRouteIds = ctrl.selectedRoutes.map(MediaRoute2Info::getId),
                    hasCastFeature = hasCastFeat
                )
            }
            val matchedId = PhoneCastSpeakerState.matchMr2ControllerId(
                candidates = candidates,
                castDeviceId = deviceId,
                verifiedAxMemberIds = verifiedAxMemberIds
            ) ?: return null
            return nonSystem.firstOrNull { it.id == matchedId && !it.isReleased }
        }

        private fun controllerById(controllerId: String): MediaRouter2.RoutingController? =
            router.controllers.firstOrNull { !it.isReleased && it.id == controllerId }

        fun snapshot(deviceId: String?, verifiedAxMemberIds: Set<String>): Mr2Snapshot? {
            val ctrl = activeController(deviceId, verifiedAxMemberIds) ?: return null
            val selected = ctrl.selectedRoutes.map(::toRecord)
            val deselectable = ctrl.deselectableRoutes.map { it.id }.toSet()
            val selectable = ctrl.selectableRoutes.map(::toRecord)
            return Mr2Snapshot(ctrl.id, selected, deselectable, selectable)
        }

        fun hasSelectedRoute(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId) ?: return false
            return ctrl.selectedRoutes.any {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
        }

        fun addSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId)
            if (ctrl == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "selectRoute failed reason=controllerNotFound controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)}"
                )
                PhoneCastVerboseLog.log(
                    "MR2",
                    "addSpeaker FAIL controllerNotFound ctrl=$controllerId route=$routeId activeCtrls=${router.controllers.map { "${it.id}(rel=${it.isReleased})" }}"
                )
                return false
            }
            val matches = ctrl.selectableRoutes.filter {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
            val target = matches.singleOrNull()
            if (target == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "selectRoute failed reason=${if (matches.isEmpty()) "notSelectable" else "ambiguous:${matches.size}"} " +
                        "controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)} selectableCount=${ctrl.selectableRoutes.size}"
                )
                PhoneCastVerboseLog.log(
                    "MR2",
                    "addSpeaker FAIL reason=${if (matches.isEmpty()) "notSelectable" else "ambiguous:${matches.size}"} " +
                        "ctrl=$controllerId route=$routeId selectable=[${ctrl.selectableRoutes.joinToString(",") { "${it.name}(${it.id.substringAfterLast(':').take(10)})" }}]"
                )
                return false
            }
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "selectRoute=${PhoneDiagnosticLog.redactIdentity(target.id)} controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} selectableCount=${ctrl.selectableRoutes.size}"
            )
            PhoneCastVerboseLog.log(
                "MR2",
                "addSpeaker CALL ctrl.selectRoute('${target.name}', ${target.id}) ctrl=$controllerId"
            )
            ctrl.selectRoute(target)
            return true
        }

        fun removeSpeaker(controllerId: String, routeId: String): Boolean {
            val ctrl = controllerById(controllerId)
            if (ctrl == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "deselectRoute failed reason=controllerNotFound controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)}"
                )
                return false
            }
            val matches = ctrl.deselectableRoutes.filter {
                it.id == routeId || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(it.id) &&
                    PhoneCastSpeakerState.isVerifiedGmsCastRouteId(routeId) &&
                    PhoneCastSpeakerState.canonicalKey(it.id) == PhoneCastSpeakerState.canonicalKey(routeId))
            }
            val target = matches.singleOrNull()
            if (target == null) {
                PhoneDiagnosticLog.record(
                    "MR2",
                    "deselectRoute failed reason=${if (matches.isEmpty()) "notDeselectable" else "ambiguous:${matches.size}"} " +
                        "controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} route=${PhoneDiagnosticLog.redactIdentity(routeId)} deselectableCount=${ctrl.deselectableRoutes.size}"
                )
                return false
            }
            PhoneDiagnosticLog.record(
                "CastSpeakers",
                "deselectRoute=${PhoneDiagnosticLog.redactIdentity(target.id)} controller=${PhoneDiagnosticLog.redactIdentity(controllerId)} deselectableCount=${ctrl.deselectableRoutes.size}"
            )
            ctrl.deselectRoute(target)
            return true
        }

        private fun toRecord(info: MediaRoute2Info): PhoneCastSpeakerState.RouteRecord {
            val isTv = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_REMOTE_TV
            val isGroup = Build.VERSION.SDK_INT >= 34 && info.type == MediaRoute2Info.TYPE_GROUP
            val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, info.description?.toString())
            val variable = info.volumeHandling == MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE && info.volumeMax > 0
            val extras = if (Build.VERSION.SDK_INT >= 34) info.deduplicationIds else emptySet()
            return PhoneCastSpeakerState.RouteRecord(
                id = info.id,
                name = info.name.toString(),
                kind = kind,
                volume = if (variable) info.volume else null,
                volumeMax = if (variable) info.volumeMax else 0,
                subtitle = info.description?.toString()?.takeIf { it.isNotBlank() },
                aliases = PhoneCastSpeakerState.normalizedAliases(info.id, extras),
                isAggregateOrGroupRoute = isGroup,
                isDynamicGroupRoute = info.id.endsWith("-groupRoute"),
                isVerifiedCastRoute = PhoneCastSpeakerState.isVerifiedGmsCastRouteId(info.id)
            )
        }
    }

    companion object {
        private const val LISTENING_CHECKPOINT_MS = 60_000L
        private const val GROUP_PURGE_REFRESH_DELAY_MS = 900L
        private const val GROUP_PURGE_REFRESH_THROTTLE_MS = 5_000L
        private var instance: PhoneCastRouting? = null
        internal fun currentOrNull(): PhoneCastRouting? = instance
        fun get(context: Context): PhoneCastRouting = instance ?: PhoneCastRouting(context.applicationContext)
            .also { instance = it }

        internal fun axRouteToRecord(
            route: MediaRouter.RouteInfo,
            isSelected: Boolean = false
        ): PhoneCastSpeakerState.RouteRecord {
            val desc = route.mediaRouteDescriptor
            val isDynamicGroup = desc?.isDynamicGroupRoute == true || route.id.endsWith("-groupRoute")
            val isGroup = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_GROUP || isDynamicGroup
            val isTv = route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_TV
            val kind = PhoneCastSpeakerState.classifyKind(isGroup, isTv, route.description)
            val variableVol = route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE &&
                route.volumeMax > 0
            val sub = when {
                kind == PhoneCastSpeakerState.SpeakerKind.GROUP -> "Speaker group"
                else -> route.description?.takeIf { it.isNotBlank() }
            }
            val dedup = desc?.deduplicationIds.orEmpty()
            return PhoneCastSpeakerState.RouteRecord(
                id = route.id,
                name = route.name.orEmpty(),
                kind = kind,
                volume = if (variableVol) route.volume else null,
                volumeMax = if (variableVol) route.volumeMax else 0,
                subtitle = sub,
                aliases = PhoneCastSpeakerState.normalizedAliases(route.id, dedup),
                isAggregateOrGroupRoute = isGroup,
                isDynamicGroupRoute = isDynamicGroup,
                isSelectedRoute = isSelected,
                hasWritableVolume = variableVol,
                isVerifiedCastRoute = true
            )
        }

        internal fun startLocalStationPlayback(
            targetStation: RadioStation?,
            player: Player?,
            browseParent: String
        ): Boolean {
            if (player == null || targetStation == null) return false
            return runCatching {
                val currentId = player.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
                val route = browseParent.ifBlank { StreamingRadioService.ROUTE_CATALOG }
                val reloadStation = {
                    val mediaId = RadioStation.scopedMediaId(targetStation.sessionItemId, route)
                    player.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId(mediaId).build())
                    player.prepare()
                    player.play()
                }
                if (currentId == targetStation.channelId) {
                    when (player.playbackState) {
                        Player.STATE_IDLE -> {
                            player.prepare()
                            player.play()
                        }
                        Player.STATE_ENDED -> {
                            if (player.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) {
                                player.seekToDefaultPosition()
                                player.prepare()
                                player.play()
                            } else {
                                reloadStation()
                            }
                        }
                        else -> {
                            if (!player.playWhenReady) player.play()
                        }
                    }
                } else {
                    reloadStation()
                }
                true
            }.getOrDefault(false)
        }

        private const val POST_RESTART_CAST_TIMEOUT_MS = 15_000L

        internal fun handoffToLocalPlayer(
            targetStation: RadioStation?,
            player: Player?,
            browseParent: String,
            markUserEndedCast: () -> Unit,
            endCastSession: () -> Unit
        ): Boolean {
            if (player == null || targetStation == null) return false
            markUserEndedCast()
            val ended = runCatching { endCastSession() }.isSuccess
            if (!ended) return false
            return startLocalStationPlayback(targetStation, player, browseParent)
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
class PhoneCastPlaybackService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, PhoneCastRouting.get(this).notification())
            isForegroundActive = true
        } catch (error: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) is a subclass.
            isForegroundActive = false
            android.util.Log.w("PhoneCastPlaybackService", "Foreground playback denied", error)
            stopSelf(startId)
        } catch (error: SecurityException) {
            isForegroundActive = false
            android.util.Log.w("PhoneCastPlaybackService", "Foreground playback permission denied", error)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        isForegroundActive = false
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal const val NOTIFICATION_ID = 7601
        @Volatile
        internal var isForegroundActive = false
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
class PhoneCastNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PhoneCastRouting.get(context).action(intent.action)
}
