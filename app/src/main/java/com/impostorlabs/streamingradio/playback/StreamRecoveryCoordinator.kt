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

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.RadioStation
import kotlin.jvm.Synchronized
import kotlin.jvm.Volatile

class NetworkRecoveryPolicy<T>(
    initialUsable: Set<T> = emptySet()
) {
    private var usableNetworks: MutableSet<T> = initialUsable.toMutableSet()

    @Synchronized
    fun update(network: T, usable: Boolean): Boolean {
        if (!usable) {
            usableNetworks.remove(network)
            return false
        }

        val wasEmpty = usableNetworks.isEmpty()
        usableNetworks.add(network)
        return wasEmpty
    }

    @Synchronized
    fun reset(usable: Set<T>): Unit {
        usableNetworks = usable.toMutableSet()
    }
}

class StreamRecoveryCoordinator(
    context: Context,
    private val player: Player,
    private val onPhaseChanged: (RecoveryPhase) -> Unit
) : Player.Listener {

    enum class RecoveryPhase {
        HEALTHY,
        BACKING_OFF,
        NO_INTERNET,
        FAILED_PERMANENT
    }

    @Volatile
    var status: RecoveryPhase = RecoveryPhase.HEALTHY
        private set

    @Volatile
    private var knownOffline: Boolean = false

    val isKnownOffline: Boolean
        get() = knownOffline

    private val mainHandler = Handler(Looper.getMainLooper())

    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager

    private val lifecycleLock = Any()

    // Each request object is a distinct lifecycle generation.
    @Volatile
    private var lifecycleRequest = LifecycleRequest(running = false)

    @Volatile
    private var activeSession: Session? = null

    private class LifecycleRequest(val running: Boolean)

    // Except for its identity, session state is confined to the main looper.
    private class Session(
        val request: LifecycleRequest,
        var recoveryAuthorized: Boolean,
        var channel: String?
    ) {
        var requiresPositiveIntent: Boolean = false
        var recovering: Boolean = false
        var permanentFailure: Boolean = false
        var transientFailures: Int = 0
        var nextRetryMs: Long = FIRST_RETRY_MS
        var pendingRetry: Runnable? = null
        var bufferingWatchdog: Runnable? = null
        var listenerAttached: Boolean = false
        var observer: ConnectivityObserver? = null
    }

    fun start(): Unit {
        val request = synchronized(lifecycleLock) {
            if (lifecycleRequest.running) {
                return
            }
            LifecycleRequest(running = true).also {
                lifecycleRequest = it
            }
        }

        onMain {
            initialize(request)
        }
    }

    fun stop(): Unit {
        val request = synchronized(lifecycleLock) {
            LifecycleRequest(running = false).also {
                lifecycleRequest = it
            }
        }

        onMain {
            if (lifecycleRequest !== request) {
                return@onMain
            }

            retireActiveSession()

            if (lifecycleRequest !== request) {
                return@onMain
            }

            knownOffline = false
            status = RecoveryPhase.HEALTHY
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int): Unit {
        dispatchPlayerCallback { session ->
            if (session.recovering) {
                return@dispatchPlayerCallback
            }

            when (playbackState) {
                Player.STATE_READY -> {
                    session.channel = currentChannel()
                    resetHealthy(session)
                }

                Player.STATE_BUFFERING -> {
                    if (canRecover(session) && player.playWhenReady) {
                        armBufferingWatchdog(session)
                    } else {
                        cancelBufferingWatchdog(session)
                    }
                }

                Player.STATE_ENDED -> {
                    cancelBufferingWatchdog(session)
                    if (
                        canRecover(session) &&
                        player.playWhenReady &&
                        shouldRecoverEndOfStream()
                    ) {
                        publishWaitingPhase(session)
                        scheduleTransientRetry(session)
                    }
                }

                else -> {
                    cancelBufferingWatchdog(session)
                }
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onPlayWhenReadyChanged(
        playWhenReady: Boolean,
        reason: Int
    ): Unit {
        dispatchPlayerCallback { session ->
            if (!playWhenReady && isAuthoritativePause(reason)) {
                session.recoveryAuthorized = false
                session.requiresPositiveIntent = true
                resetHealthy(session)
                return@dispatchPlayerCallback
            }

            if (session.recovering) {
                return@dispatchPlayerCallback
            }

            if (playWhenReady) {
                session.recoveryAuthorized = true
                session.requiresPositiveIntent = false
                session.channel = currentChannel()
                if (player.playbackState == Player.STATE_BUFFERING) {
                    armBufferingWatchdog(session)
                }
                return@dispatchPlayerCallback
            }

            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                cancelRetry(session)
                if (shouldRecoverEndOfStream()) {
                    recover(session)
                }
            }
        }
    }

    override fun onPlayerError(error: PlaybackException): Unit {
        dispatchPlayerCallback { session ->
            handleFailure(session, error)
        }
    }

    override fun onMediaItemTransition(
        mediaItem: MediaItem?,
        reason: Int
    ): Unit {
        dispatchPlayerCallback { session ->
            if (session.recovering) {
                return@dispatchPlayerCallback
            }

            val channel = RadioStation.parseChannelId(mediaItem?.mediaId)
            val sameChannel = channel != null && channel == session.channel
            session.channel = channel

            if (!sameChannel) {
                if (!session.requiresPositiveIntent) {
                    session.recoveryAuthorized = player.playWhenReady
                }
                resetHealthy(session)
                if (canRecover(session) &&
                    player.playWhenReady &&
                    player.playbackState == Player.STATE_BUFFERING
                ) {
                    armBufferingWatchdog(session)
                }
            }
        }
    }

    private fun initialize(request: LifecycleRequest) {
        if (lifecycleRequest !== request) {
            return
        }

        retireActiveSession()

        if (lifecycleRequest !== request) {
            return
        }

        val authorized = player.playWhenReady
        val channel = currentChannel()

        if (lifecycleRequest !== request) {
            return
        }

        val session = Session(request, authorized, channel)
        knownOffline = false
        activeSession = session

        session.listenerAttached = true
        player.addListener(this)

        if (!isActive(session)) {
            return
        }

        publishPhase(session, RecoveryPhase.HEALTHY)

        if (isActive(session)) {
            attachConnectivity(session)
        }
    }

    private fun retireActiveSession() {
        val session = activeSession ?: return
        activeSession = null

        cancelRetry(session)
        cancelBufferingWatchdog(session)
        session.recoveryAuthorized = false
        session.requiresPositiveIntent = false
        session.channel = null
        session.permanentFailure = false
        session.transientFailures = 0
        session.nextRetryMs = FIRST_RETRY_MS

        val observer = session.observer
        session.observer = null
        observer?.invalidate()

        val listenerAttached = session.listenerAttached
        session.listenerAttached = false

        try {
            if (listenerAttached) {
                player.removeListener(this)
            }
        } finally {
            observer?.unregister()
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            action()
        } else {
            mainHandler.post(Runnable { action() })
        }
    }

    private fun dispatchPlayerCallback(action: (Session) -> Unit) {
        val session = activeSession ?: return
        if (!isActive(session)) {
            return
        }

        onMain {
            if (isActive(session)) {
                action(session)
            }
        }
    }

    private fun isActive(session: Session): Boolean =
        activeSession === session &&
            lifecycleRequest === session.request &&
            session.request.running

    private fun canRecover(session: Session): Boolean =
        isActive(session) &&
            session.recoveryAuthorized &&
            !session.requiresPositiveIntent

    private fun currentChannel(): String? =
        RadioStation.parseChannelId(player.currentMediaItem?.mediaId)

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun shouldRecoverEndOfStream(): Boolean {
        if (!BuildConfig.IS_AUTOMOTIVE) return true

        // Resolved radio items are live even when a progressive stream's
        // timeline reports a finite duration after a clean disconnect, and
        // must reconnect instead of advancing to the next station in queue.
        // Other AAOS media keeps its normal completion behavior.
        val item = player.currentMediaItem ?: return false
        return item.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_RADIO_STATION
    }

    private fun isAuthoritativePause(reason: Int): Boolean =
        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
            reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY

    private fun publishPhase(session: Session, phase: RecoveryPhase) {
        if (!isActive(session) || status == phase) {
            return
        }

        status = phase
        onPhaseChanged(phase)
    }

    private fun publishWaitingPhase(session: Session) {
        publishPhase(
            session,
            if (knownOffline) {
                RecoveryPhase.NO_INTERNET
            } else {
                RecoveryPhase.BACKING_OFF
            }
        )
    }

    private fun resetHealthy(session: Session) {
        if (!isActive(session)) {
            return
        }

        cancelRetry(session)
        cancelBufferingWatchdog(session)
        session.nextRetryMs = FIRST_RETRY_MS
        session.transientFailures = 0
        session.permanentFailure = false
        publishPhase(session, RecoveryPhase.HEALTHY)
    }

    private fun armBufferingWatchdog(session: Session) {
        if (session.bufferingWatchdog != null || !canRecover(session) || knownOffline) {
            return
        }
        val baselineBufferedMs = player.bufferedPosition
        val watchdog = object : Runnable {
            override fun run() {
                if (!isActive(session) || session.bufferingWatchdog !== this) return
                session.bufferingWatchdog = null
                if (!canRecover(session) || !player.playWhenReady) return
                if (player.playbackState == Player.STATE_BUFFERING) {
                    if (player.bufferedPosition > baselineBufferedMs) {
                        armBufferingWatchdog(session)
                    } else {
                        handleFailure(session, java.io.IOException("Stream buffering timed out"))
                    }
                }
            }
        }
        session.bufferingWatchdog = watchdog
        if (!mainHandler.postDelayed(watchdog, BUFFERING_WATCHDOG_MS)) {
            if (session.bufferingWatchdog === watchdog) {
                session.bufferingWatchdog = null
            }
        }
    }

    private fun cancelBufferingWatchdog(session: Session) {
        val watchdog = session.bufferingWatchdog ?: return
        session.bufferingWatchdog = null
        mainHandler.removeCallbacks(watchdog)
    }

    private fun handleFailure(session: Session, error: Throwable) {
        if (!canRecover(session)) {
            return
        }

        cancelBufferingWatchdog(session)
        val permanent = isPermanentStreamFailure(error)
        if (permanent) {
            session.permanentFailure = true
            cancelRetry(session)
            publishPhase(session, RecoveryPhase.FAILED_PERMANENT)
            scheduleRetry(session, PERMANENT_RECHECK_MS)
        } else {
            if (!knownOffline) {
                session.transientFailures += 1
            }
            if (!knownOffline && session.transientFailures >= UNREACHABLE_FAILURE_THRESHOLD) {
                session.permanentFailure = true
                cancelRetry(session)
                publishPhase(session, RecoveryPhase.FAILED_PERMANENT)
                scheduleRetry(session, PERMANENT_RECHECK_MS)
            } else {
                session.permanentFailure = false
                publishWaitingPhase(session)
                scheduleTransientRetry(session)
            }
        }
    }

    private fun cancelRetry(session: Session) {
        val retry = session.pendingRetry ?: return
        session.pendingRetry = null
        mainHandler.removeCallbacks(retry)
    }

    private fun scheduleTransientRetry(session: Session) {
        val delayMs = session.nextRetryMs
        if (scheduleRetry(session, delayMs)) {
            session.nextRetryMs = minOf(delayMs * 2L, MAX_RETRY_MS)
        }
    }

    private fun scheduleRetry(session: Session, delayMs: Long): Boolean {
        if (
            !canRecover(session) ||
            knownOffline ||
            session.pendingRetry != null
        ) {
            return false
        }

        val retry = RetryTask(session)
        session.pendingRetry = retry

        if (!mainHandler.postDelayed(retry, delayMs)) {
            if (session.pendingRetry === retry) {
                session.pendingRetry = null
            }
            return false
        }

        return true
    }

    private inner class RetryTask(
        private val session: Session
    ) : Runnable {
        override fun run() {
            if (!isActive(session) || session.pendingRetry !== this) {
                return
            }

            session.pendingRetry = null

            if (!canRecover(session)) {
                return
            }

            if (knownOffline) {
                publishPhase(session, RecoveryPhase.NO_INTERNET)
            } else {
                recover(session)
            }
        }
    }

    private fun recover(session: Session) {
        if (!canRecover(session) || session.recovering) {
            return
        }

        cancelRetry(session)

        if (knownOffline) {
            publishPhase(session, RecoveryPhase.NO_INTERNET)
            return
        }

        session.recovering = true
        try {
            publishPhase(session, RecoveryPhase.BACKING_OFF)

            if (!canRecover(session)) {
                return
            }

            try {
                player.stop()
                if (!canRecover(session)) {
                    return
                }

                player.seekToDefaultPosition()
                if (!canRecover(session)) {
                    return
                }

                player.prepare()
                if (!canRecover(session)) {
                    return
                }

                player.play()
            } catch (error: RuntimeException) {
                if (isActive(session)) {
                    handleFailure(session, error)
                }
            }
        } finally {
            session.recovering = false
        }

        if (canRecover(session)) {
            when (player.playbackState) {
                Player.STATE_READY -> {
                    session.channel = currentChannel()
                    resetHealthy(session)
                }
                Player.STATE_BUFFERING -> {
                    if (player.playWhenReady) {
                        armBufferingWatchdog(session)
                    }
                }
            }
        }
    }

    private fun attachConnectivity(session: Session) {
        val manager = connectivityManager ?: return
        if (!isActive(session)) {
            return
        }

        val observer = ConnectivityObserver(session, manager)
        session.observer = observer

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.registerNetworkCallback(request, observer, mainHandler)
            } else {
                manager.registerNetworkCallback(request, observer)
            }
        } catch (_: SecurityException) {
            abandonObserver(session, observer)
            return
        } catch (_: IllegalArgumentException) {
            abandonObserver(session, observer)
            return
        }

        observer.finishRegistration()
    }

    private fun abandonObserver(
        session: Session,
        observer: ConnectivityObserver
    ) {
        observer.invalidate()
        if (session.observer === observer) {
            session.observer = null
        }
    }

    private fun isUsable(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null &&
            capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET
            ) &&
            capabilities.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )

    private fun acceptConnectivity(session: Session, usable: Set<Network>) {
        if (!isActive(session)) {
            return
        }

        val wasOffline = knownOffline
        val wasWaiting =
            session.pendingRetry != null || status != RecoveryPhase.HEALTHY

        knownOffline = usable.isEmpty()

        if (knownOffline) {
            cancelRetry(session)
            cancelBufferingWatchdog(session)
        }

        if (!canRecover(session)) {
            return
        }

        if (knownOffline) {
            if (wasWaiting && !session.permanentFailure) {
                publishPhase(session, RecoveryPhase.NO_INTERNET)
            }
            return
        }

        if (!wasOffline) {
            return
        }

        session.nextRetryMs = FIRST_RETRY_MS
        session.transientFailures = 0

        if (status == RecoveryPhase.HEALTHY && session.pendingRetry == null) {
            val playbackState = player.playbackState
            if (
                playbackState == Player.STATE_READY ||
                (playbackState == Player.STATE_ENDED && !shouldRecoverEndOfStream())
            ) {
                return
            }
        }

        recover(session)
    }

    private inner class ConnectivityObserver(
        private val session: Session,
        private val manager: ConnectivityManager
    ) : ConnectivityManager.NetworkCallback() {

        private val observationLock = Any()

        @Volatile
        private var valid: Boolean = true

        // Guarded by observationLock so receipt can supersede a snapshot
        // before the callback's main-looper work has executed.
        private var callbackObserved: Boolean = false

        // Membership and registration state are confined to the main looper.
        private val callbackUsableNetworks = mutableSetOf<Network>()
        private var callbackProcessed: Boolean = false
        private var registered: Boolean = false

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            observe(network, networkCapabilities)
        }

        override fun onLost(network: Network) {
            observe(network, null)
        }

        private fun observe(
            network: Network,
            capabilities: NetworkCapabilities?
        ) {
            val accepted = synchronized(observationLock) {
                if (!valid || !isActive(session)) {
                    false
                } else {
                    callbackObserved = true
                    true
                }
            }

            if (!accepted) {
                return
            }

            onMain {
                if (!isCurrent()) {
                    return@onMain
                }

                if (isUsable(capabilities)) {
                    callbackUsableNetworks.add(network)
                } else {
                    callbackUsableNetworks.remove(network)
                }
                callbackProcessed = true

                if (registered) {
                    acceptConnectivity(session, callbackUsableNetworks.toSet())
                }
            }
        }

        fun finishRegistration() {
            registered = true

            if (!isCurrent()) {
                invalidate()
                unregister()
                return
            }

            // Synchronous registration callbacks are published only after
            // registration succeeds.
            if (callbackProcessed) {
                acceptConnectivity(session, callbackUsableNetworks.toSet())
            }

            if (!isCurrent() || hasObservedCallback()) {
                return
            }

            val baseline = try {
                val usable = mutableSetOf<Network>()
                for (network in manager.allNetworks) {
                    if (isUsable(manager.getNetworkCapabilities(network))) {
                        usable.add(network)
                    }
                }
                usable.toSet()
            } catch (_: SecurityException) {
                return
            }

            if (isCurrent() && !hasObservedCallback()) {
                // Seed callback membership before publishing so callbacks for
                // one network retain baseline networks not yet reported.
                callbackUsableNetworks.addAll(baseline)
                acceptConnectivity(session, callbackUsableNetworks.toSet())
            }
        }

        private fun hasObservedCallback(): Boolean =
            synchronized(observationLock) {
                callbackObserved
            }

        private fun isCurrent(): Boolean =
            valid && isActive(session) && session.observer === this

        fun invalidate() {
            synchronized(observationLock) {
                valid = false
            }
        }

        fun unregister() {
            invalidate()

            if (!registered) {
                return
            }
            registered = false

            try {
                manager.unregisterNetworkCallback(this)
            } catch (_: SecurityException) {
                // Observation is already invalidated.
            } catch (_: IllegalArgumentException) {
                // Observation is already invalidated.
            }
        }
    }

    private companion object {
        const val FIRST_RETRY_MS: Long = 1_500L
        const val MAX_RETRY_MS: Long = 24_000L
        const val PERMANENT_RECHECK_MS: Long = 25_000L
        const val BUFFERING_WATCHDOG_MS: Long = 12_000L
        const val UNREACHABLE_FAILURE_THRESHOLD: Int = 4
    }
}
