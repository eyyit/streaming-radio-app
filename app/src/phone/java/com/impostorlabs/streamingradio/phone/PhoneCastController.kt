package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import android.view.ViewGroup
import androidx.appcompat.view.ContextThemeWrapper
import androidx.mediarouter.app.MediaRouteButton
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.SessionState
import com.google.android.gms.common.images.WebImage
import org.json.JSONArray
import org.json.JSONObject
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionTransferCallback
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.cast.framework.media.RemoteMediaClient.Callback
import com.google.android.gms.cast.MediaLoadRequestData
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation

/** Phone-flavor Cast routing. Local playback remains the fallback until remote load succeeds. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneCastController(
    private val activity: Context,
    private val localController: () -> MediaController?,
    private val currentStation: () -> RadioStation?,
    private val onMessage: (String) -> Unit,
    private val onPlaybackChanged: () -> Unit,
    private val handoffLease: () -> PhoneCastHandoffLease? = { null },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit = defaultDelayedScheduler(),
    private val nowPlayingSnapshot: () -> NowPlayingCastPayload? = { null },
    private val stationById: (String) -> RadioStation? = { null },
    private val isOnlineArtworkEnabled: () -> Boolean = {
        activity.applicationContext?.let { AppPreferences(it).onlineArtworkEnabled } ?: false
    },
    private val fallbackStation: () -> RadioStation? = { null },
    private val prepareLocalForFormatProbe: (RadioStation) -> String? = { null }
) {
    data class NowPlayingCastPayload(
        val stationId: String,
        val stationName: String,
        val title: String?,
        val artist: String?,
        val subtitle: String?,
        val artworkUrl: String?,
        val streamQuality: String? = null,
        val artworkExplicitlyCleared: Boolean = false,
        val ownerToken: String? = null
    ) {
        fun toJson(): String = JSONObject().apply {
            put("stationId", stationId)
            put("stationName", stationName)
            put("title", title?.takeIf { it.isNotBlank() } ?: stationName)
            put("artist", artist.orEmpty())
            put("subtitle", subtitle.orEmpty())
            put("streamQuality", streamQuality.orEmpty())
            put("artworkUrl", if (artworkExplicitlyCleared) "" else artworkUrl?.takeIf(::isSafeHttpsUrl).orEmpty())
            put("artworkExplicitlyCleared", artworkExplicitlyCleared)
            if (!ownerToken.isNullOrBlank()) put(CUSTOM_OWNER_TOKEN, ownerToken)
        }.toString()
    }

    internal enum class ReconcileTrigger {
        DEVICE_OR_APP_CHANGED, APP_STATUS_CHANGED, ROUTE_CHANGED, TRANSFER_COMPLETED, TRANSFER_FAILED
    }

    private enum class LoadAuthSource {
        NONE, USER_SELECTED_RECEIVER, CORRELATED_TRANSITION, EXPLICIT_USER_ACTION
    }

    private data class CorrelatedTransition(
        val sourceSession: CastSession?,
        val uri: String,
        val stationId: String?,
        val shouldPlay: Boolean,
        val intentEpoch: Long,
        val createdAtMs: Long,
        val allowResumeInitialLoad: Boolean,
        val fromPlannedMigration: Boolean = false
    )

    private data class PlannedMigration(
        val opId: Long,
        val sourceSession: CastSession?,
        val targetAliases: Set<String>,
        val targetName: String,
        val uri: String,
        val stationId: String?,
        val shouldPlay: Boolean,
        val intentEpoch: Long,
        val createdAtMs: Long,
        val deadlineMs: Long
    )

    private data class StatusAttempt(
        val attachmentGeneration: Int,
        val attemptToken: Int,
        var intentEpoch: Long,
        var authSource: LoadAuthSource,
        val retryCount: Int = 0,
        var resultSucceeded: Boolean = false,
        var callbackObserved: Boolean = false,
        var requestedPlayState: Boolean? = null
    )

    private data class PlaybackCommand(
        val client: RemoteMediaClient,
        val attachmentGeneration: Int,
        val requestGeneration: Int,
        val intentEpoch: Long,
        val wantPlay: Boolean,
        val migrationOpId: Long?,
        var resultSucceeded: Boolean = false,
        var allowObservedSuccess: Boolean = false
    )

    private var playbackCommand: PlaybackCommand? = null
    private var cancelPlaybackTimer: (() -> Unit)? = null
    private var cancelStopTimer: (() -> Unit)? = null
    private var metadataGeneration = 0L
    private var metadataSendToken = 0L
    private var inFlightNowPlayingJson: String? = null
    private var queuedNowPlayingPayload: NowPlayingCastPayload? = null
    private var metadataDeliveryUncertain = false
    private var metadataRetryCount = 0
    private var cancelMetadataTimer: (() -> Unit)? = null
    private var cancelMetadataRetryTimer: (() -> Unit)? = null

    private val castContext by lazy { CastContext.getSharedInstance(activity) }
    private var active = false
    private var sessionListenerRegistered = false
    private var attachedSession: CastSession? = null
    private var attachedDeviceId: String? = null
    private var remoteClient: RemoteMediaClient? = null
    private var remoteCallback: Callback? = null
    private var receiverLoadLease: PhoneCastHandoffLease? = null
    private var receiverLoadUri: String? = null
    private var receiverLoadStationId: String? = null
    private var receiverLoadIntentEpoch = 0L
    private var receiverLoadMigrationOpId: Long? = null
    private var loadedUri: String? = null
    private var loadedStationId: String? = null
    private var correlatedTransition: CorrelatedTransition? = null
    private var nextMigrationOpId = 0L
    private var plannedMigration: PlannedMigration? = null
    private var plannedMigrationAttachmentGeneration: Int? = null
    private var confirmedMigrationAttachmentGeneration: Int? = null
    private var migrationPlaybackTarget: Boolean? = null
    private var migrationPlaybackCommandInFlight = false
    private var revokedMigrationTargetAliases: Set<String>? = null
    private var revokedMigrationUntilMs = 0L
    private val revokedMigrationSessions = mutableListOf<WeakReference<CastSession>>()
    private val endedSessions = ArrayDeque<Int>()
    private var intentEpoch = 0L
    private var userEndedSession: CastSession? = null
    private var remoteShouldPlay = true
    private var receiverPlayPending = false
    private var pendingStop = false
    private var receiverLoadAwaitingFormat: PlaybackTarget? = null
    private var lastObservedLocalTarget: PlaybackTarget? = null
    private var lastObservedLocalTracks: androidx.media3.common.Tracks? = null
    private var staleLocalTracks: androidx.media3.common.Tracks? = null
    private var unconfirmedStop = false
    private var requestGeneration = 0
    private var attachmentGeneration = 0
    private var statusAttemptToken = 0
    private var currentStatusAttempt: StatusAttempt? = null
    private var cancelStatusTimer: (() -> Unit)? = null
    private var statusResolvedGeneration: Int? = null
    private var statusFailedGeneration: Int? = null
    private var passiveResumeAttachment: Boolean = false
    private var initialLoadAllowedGeneration: Int? = null
    private var recoveryLoadAllowedGeneration: Int? = null
    private var explicitPlayRequestedGeneration: Int? = null
    private var explicitStationSelection: String? = null
    private var explicitQueueNavigationPending = false
    private var explicitQueueTarget: PlaybackTarget? = null
    private var unavailable = false
    private var mayLoadForSession = false
    private var castButton: WeakReference<MediaRouteButton>? = null
    private var failedUri: String? = null
    private data class IssuedOwnerToken(
        val token: String,
        val sessionRef: WeakReference<CastSession>,
        val sessionId: String?,
        val deviceId: String?,
        val stationId: String
    ) {
        fun matchesSession(session: CastSession?): Boolean {
            if (session == null) return false
            if (sessionRef.get() === session) return true
            val currentSessionId = runCatching { session.sessionId }.getOrNull()?.takeIf { it.isNotBlank() }
            if (sessionId != null && currentSessionId == sessionId) return true
            val currentDeviceId = runCatching { session.castDevice?.deviceId }.getOrNull()?.takeIf { it.isNotBlank() }
            return deviceId != null && currentDeviceId == deviceId
        }
    }

    private var lastLoggedRemoteStatus: String? = null
    private var lastSentNowPlayingJson: String? = null
    private var activeOwnerToken: String? = null
    private var issuedOwnerToken: IssuedOwnerToken? = null

    private fun commitOwnerToken(session: CastSession?, stationId: String, token: String) {
        activeOwnerToken = token
        issuedOwnerToken = session?.let {
            IssuedOwnerToken(
                token = token,
                sessionRef = WeakReference(it),
                sessionId = runCatching { it.sessionId }.getOrNull()?.takeIf { id -> id.isNotBlank() },
                deviceId = runCatching { it.castDevice?.deviceId }.getOrNull()?.takeIf { id -> id.isNotBlank() },
                stationId = stationId
            )
        }
    }

    private fun clearOwnerTokens() {
        activeOwnerToken = null
        issuedOwnerToken = null
    }

    private data class PlaybackTarget(val mediaId: String?, val uri: String?)

    private val castListener = object : Cast.Listener() {
        override fun onDeviceNameChanged() {
            PhoneCastVerboseLog.log("CastSession", "Cast.Listener.onDeviceNameChanged device='${attachedSession?.castDevice?.friendlyName}' id=${attachedSession?.castDevice?.deviceId}")
            reconcileCurrentSession(ReconcileTrigger.DEVICE_OR_APP_CHANGED)
        }
        override fun onApplicationMetadataChanged(applicationMetadata: ApplicationMetadata?) {
            PhoneCastVerboseLog.log("CastSession", "Cast.Listener.onApplicationMetadataChanged appId=${applicationMetadata?.applicationId} name='${applicationMetadata?.name}'")
            reconcileCurrentSession(ReconcileTrigger.DEVICE_OR_APP_CHANGED)
        }
        override fun onApplicationStatusChanged() {
            PhoneCastVerboseLog.log("CastSession", "Cast.Listener.onApplicationStatusChanged status='${attachedSession?.applicationStatus}'")
            reconcileCurrentSession(ReconcileTrigger.APP_STATUS_CHANGED)
        }
    }

    private val transferCallback = object : SessionTransferCallback() {
        override fun onTransferring(transferType: Int) {
            PhoneCastVerboseLog.log("CastSession", "SessionTransferCallback.onTransferring type=$transferType active=$active")
            if (!active) return
            captureCorrelatedTransition(allowResumeInitialLoad = true)
        }

        override fun onTransferred(transferType: Int, sessionState: SessionState) {
            PhoneCastVerboseLog.log("CastSession", "SessionTransferCallback.onTransferred type=$transferType active=$active")
            if (!active) return
            reconcileCurrentSession(ReconcileTrigger.TRANSFER_COMPLETED)
        }

        override fun onTransferFailed(transferType: Int, reason: Int) {
            PhoneCastVerboseLog.log("CastSession", "SessionTransferCallback.onTransferFailed type=$transferType reason=$reason active=$active")
            if (!active) return
            correlatedTransition = null
            recoveryLoadAllowedGeneration = null
            if (currentStatusAttempt?.authSource == LoadAuthSource.CORRELATED_TRANSITION) {
                cancelStatusAttempt()
            }
            reconcileCurrentSession(ReconcileTrigger.TRANSFER_FAILED)
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            PhoneDiagnosticLog.record("Cast", "onSessionStarting device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)}")
            PhoneCastVerboseLog.log("CastSession", "onSessionStarting device='${session.castDevice?.friendlyName}' devId=${session.castDevice?.deviceId}")
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            PhoneDiagnosticLog.record(
                "Cast",
                "onSessionStarted device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} id=${PhoneDiagnosticLog.redactIdentity(sessionId)}"
            )
            PhoneCastVerboseLog.log(
                "CastSession",
                "onSessionStarted device='${session.castDevice?.friendlyName}' devId=${session.castDevice?.deviceId} sessionId=$sessionId token=${System.identityHashCode(session)}"
            )
            unmarkEndedSession(session)
            val planned = freshPlannedMigration()
            if (planned != null) {
                when {
                    session === planned.sourceSession -> attach(session, authSource = LoadAuthSource.NONE)
                    matchesPlannedTarget(session, planned) ->
                        attach(session, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
                    else -> {
                        revokePlannedMigration(recordTombstone = true, rejectedSession = session)
                        attach(session, authSource = LoadAuthSource.NONE)
                    }
                }
                return
            }
            if (isRevokedMigrationSession(session)) {
                attach(session, authSource = LoadAuthSource.NONE)
                return
            }
            attach(session, authSource = LoadAuthSource.USER_SELECTED_RECEIVER)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionStartFailed device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} error=$error")
            android.util.Log.w("PhoneCastController", "Cast session start failed: code=$error")
            if (freshPlannedMigration() != null) {
                revokePlannedMigration(recordTombstone = true)
                onPlaybackChanged()
            }
            if (attachedSession != null && session !== attachedSession) return
            clearRemote()
            onMessage("Could not connect to Cast device (error $error).")
        }

        override fun onSessionEnding(session: CastSession) {
            PhoneDiagnosticLog.record("Cast", "onSessionEnding device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)}")
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionEnded device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} error=$error")
            PhoneCastVerboseLog.log(
                "CastSession",
                "onSessionEnded device='${session.castDevice?.friendlyName}' devId=${session.castDevice?.deviceId} error=$error token=${System.identityHashCode(session)}"
            )
            endSession(session)
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            PhoneDiagnosticLog.record("Cast", "onSessionResuming id=${PhoneDiagnosticLog.redactIdentity(sessionId)}")
            PhoneCastVerboseLog.log("CastSession", "onSessionResuming device='${session.castDevice?.friendlyName}' sessionId=$sessionId")
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            PhoneDiagnosticLog.record("Cast", "onSessionResumed device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)} wasSuspended=$wasSuspended")
            PhoneCastVerboseLog.log(
                "CastSession",
                "onSessionResumed device='${session.castDevice?.friendlyName}' devId=${session.castDevice?.deviceId} wasSuspended=$wasSuspended token=${System.identityHashCode(session)}"
            )
            unmarkEndedSession(session)
            val planned = freshPlannedMigration()
            if (planned != null && session !== planned.sourceSession) {
                if (matchesPlannedTarget(session, planned)) {
                    attach(session, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
                } else {
                    revokePlannedMigration(recordTombstone = true, rejectedSession = session)
                    attach(session, authSource = LoadAuthSource.NONE, passiveResume = true)
                }
                return
            }
            if (isRevokedMigrationSession(session)) {
                attach(session, authSource = LoadAuthSource.NONE, passiveResume = true)
                return
            }
            val transition = freshCorrelatedTransition()
            val authSource = if (transition != null && (wasSuspended || transition.allowResumeInitialLoad)) {
                LoadAuthSource.CORRELATED_TRANSITION
            } else LoadAuthSource.NONE
            attach(session, authSource = authSource, passiveResume = authSource == LoadAuthSource.NONE)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionResumeFailed error=$error")
            val hadPlannedMigration = freshPlannedMigration() != null
            if (hadPlannedMigration) {
                revokePlannedMigration(recordTombstone = true)
                onPlaybackChanged()
            }
            // Discard dead saved sessions in GMS only if no other Cast session is active,
            // so subsequent foreground transitions do not loop retrying a stale receiver
            // session (for example error 2152 TIMEOUT hours later).
            val current = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
            if ((attachedSession == null || attachedSession === session) &&
                (current == null || current === session)
            ) {
                runCatching { castContext.sessionManager.endCurrentSession(false) }
            }
            if (attachedSession != null && session !== attachedSession) return
            val wasAttached = attachedSession != null
            clearRemote()
            if (hadPlannedMigration || wasAttached) {
                onMessage("Could not resume Cast session (error $error).")
            }
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            PhoneDiagnosticLog.record("Cast", "onSessionSuspended reason=$reason")
            PhoneCastVerboseLog.log(
                "CastSession",
                "onSessionSuspended device='${session.castDevice?.friendlyName}' reason=$reason token=${System.identityHashCode(session)} active=$active"
            )
            if (!active) return
            if (attachedSession != null && session !== attachedSession) return
            captureCorrelatedTransition(allowResumeInitialLoad = true)
            resetNowPlayingDelivery()
            cancelStatusAttempt()
            cancelPlaybackCommand()
            cancelStopTimer?.invoke()
            cancelStopTimer = null
            requestGeneration += 1
            attachmentGeneration += 1
            remoteClient?.let { old -> remoteCallback?.let(old::unregisterCallback) }
            remoteCallback = null
            statusResolvedGeneration = null
            statusFailedGeneration = null
            passiveResumeAttachment = false
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            explicitPlayRequestedGeneration = null
            receiverPlayPending = false
            pendingStop = false
            receiverLoadAwaitingFormat = null
            receiverLoadUri = null
            receiverLoadStationId = null
            receiverLoadMigrationOpId = null
            receiverLoadLease?.close()
            receiverLoadLease = null
            onPlaybackChanged()
        }
    }

    fun createButton(parent: ViewGroup): MediaRouteButton = MediaRouteButton(
        ContextThemeWrapper(parent.context, R.style.ThemeOverlay_StreamingRadioPhone_CastButton)
    ).also { button ->
        castButton = WeakReference(button)
        button.contentDescription = "Cast to a device"
        val size = activity.resources.displayMetrics.density.let { (48 * it).toInt() }
        button.minimumWidth = size
        button.minimumHeight = size
        button.setPadding(size / 6, size / 6, size / 6, size / 6)
        parent.addView(button)
        try {
            CastButtonFactory.setUpMediaRouteButton(parent.context, button)
            button.dialogFactory = PhoneCastReceiverDialogFactory
        } catch (_: RuntimeException) {
            markUnavailable()
        }
    }

    fun onStart() {
        active = true
        if (unavailable) return
        runCatching {
            if (!sessionListenerRegistered) {
                castContext.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
                runCatching { castContext.addSessionTransferCallback(transferCallback) }
                sessionListenerRegistered = true
            }
            val session = castContext.sessionManager.currentCastSession
            if (session == null) clearRemote()
            else attach(session, authSource = LoadAuthSource.NONE, passiveResume = attachedSession == null)
        }.onFailure {
            markUnavailable()
            onPlaybackChanged()
        }
    }

    fun onStop() {
        active = false
        resetNowPlayingDelivery()
        cancelStatusAttempt()
        if (!unavailable && sessionListenerRegistered) runCatching {
            castContext.sessionManager.removeSessionManagerListener(sessionListener, CastSession::class.java)
            runCatching { castContext.removeSessionTransferCallback(transferCallback) }
            sessionListenerRegistered = false
        }
        attachedSession?.let { session -> runCatching { session.removeCastListener(castListener) } }
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        remoteCallback = null
        onPlaybackChanged()
    }

    /** Called before user-initiated disconnect/stop so the ending session never triggers recovery. */
    fun onUserEndedCast() {
        cancelPlaybackCommand()
        intentEpoch += 1
        userEndedSession = attachedSession
        clearOwnerTokens()
        resetNowPlayingDelivery()
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        cancelStatusAttempt()
        cancelPlaybackCommand()
        cancelStopTimer?.invoke()
        cancelStopTimer = null
        requestGeneration += 1
        receiverPlayPending = false
        pendingStop = false
        receiverLoadAwaitingFormat = null
        receiverLoadUri = null
        receiverLoadStationId = null
        receiverLoadMigrationOpId = null
        receiverLoadLease?.close()
        receiverLoadLease = null
        onPlaybackChanged()
    }

    /** Registers destination-specific intent before route selection and its callbacks. */
    internal fun preparePlannedMigration(
        targetAliases: Set<String>,
        targetName: String,
        deadlineMs: Long = MIGRATION_TTL_MS
    ): Boolean {
        if (!active) return false
        val source = attachedSession ?: return false
        if (source === userEndedSession) return false
        val uri = receiverLoadUri ?: loadedUri ?: return false
        val normalizedTargetAliases = normalizeReceiverAliases(targetAliases)
        if (normalizedTargetAliases.isEmpty()) return false
        val now = clockMs()
        val shouldPlay = isRemotePlaying()
        val stationId = receiverLoadStationId ?: loadedStationId
        val planned = PlannedMigration(
            opId = ++nextMigrationOpId,
            sourceSession = source,
            targetAliases = normalizedTargetAliases,
            targetName = targetName,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = now,
            deadlineMs = deadlineMs.coerceAtLeast(1_000L)
        )
        plannedMigration = planned
        plannedMigrationAttachmentGeneration = null
        confirmedMigrationAttachmentGeneration = null
        migrationPlaybackTarget = null
        migrationPlaybackCommandInFlight = false
        receiverLoadMigrationOpId = null
        revokedMigrationTargetAliases = null
        revokedMigrationUntilMs = 0L
        revokedMigrationSessions.clear()
        correlatedTransition = CorrelatedTransition(
            sourceSession = source,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = now,
            allowResumeInitialLoad = true,
            fromPlannedMigration = true
        )
        return true
    }

    internal fun endCastSessionWithGuard(stopApplication: Boolean, endAction: () -> Unit): Boolean {
        val prevUserEnded = userEndedSession
        userEndedSession = attachedSession
        val ended = runCatching { endAction() }.isSuccess
        if (ended) onUserEndedCast() else userEndedSession = prevUserEnded
        return ended
    }

    internal fun cancelPlannedMigration() {
        revokePlannedMigration(recordTombstone = true)
    }

    internal fun isConfirmedMigrationSession(session: CastSession?): Boolean =
        session != null && session === attachedSession &&
            confirmedMigrationAttachmentGeneration == attachmentGeneration && isCasting()

    internal fun hasActivePlannedMigration(): Boolean = freshPlannedMigration() != null
    internal fun currentAttachedSession(): CastSession? = attachedSession
    internal fun currentRawCastSession(): CastSession? =
        runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
    internal fun endedSessionTokens(): Set<Int> = endedSessions.toSet()

    private fun recordEndedSession(session: CastSession) {
        val token = System.identityHashCode(session)
        endedSessions.remove(token)
        endedSessions.addLast(token)
        while (endedSessions.size > MAX_ENDED_SESSION_HISTORY) endedSessions.removeFirst()
    }

    private fun unmarkEndedSession(session: CastSession) {
        endedSessions.remove(System.identityHashCode(session))
    }

    private fun clearPlannedMigrationState() {
        revokePlannedMigration(recordTombstone = false)
    }

    private fun revokePlannedMigration(
        recordTombstone: Boolean,
        rejectedSession: CastSession? = null
    ) {
        val old = plannedMigration
        if (playbackCommand?.migrationOpId != null) cancelPlaybackCommand()
        val oldAttachGen = plannedMigrationAttachmentGeneration
        plannedMigration = null
        plannedMigrationAttachmentGeneration = null
        confirmedMigrationAttachmentGeneration = null
        migrationPlaybackTarget = null
        migrationPlaybackCommandInFlight = false
        if (correlatedTransition?.fromPlannedMigration == true) correlatedTransition = null
        val hadMigrationLoad = receiverLoadMigrationOpId != null &&
            (old == null || receiverLoadMigrationOpId == old.opId)
        if (hadMigrationLoad || (oldAttachGen != null && oldAttachGen == attachmentGeneration && receiverLoadUri != null)) {
            cancelPlaybackCommand()
            cancelStopTimer?.invoke()
            cancelStopTimer = null
            requestGeneration += 1
            receiverLoadUri = null
            receiverLoadStationId = null
            receiverLoadMigrationOpId = null
            receiverPlayPending = false
            receiverLoadLease?.close()
            receiverLoadLease = null
        }
        if (oldAttachGen != null && oldAttachGen == attachmentGeneration) {
            recoveryLoadAllowedGeneration = null
            if (currentStatusAttempt?.attachmentGeneration == oldAttachGen &&
                currentStatusAttempt?.authSource == LoadAuthSource.CORRELATED_TRANSITION
            ) {
                cancelStatusAttempt()
            }
            if (loadedUri == null) {
                mayLoadForSession = false
                initialLoadAllowedGeneration = null
            }
        }
        if (rejectedSession != null) markRevokedMigrationSession(rejectedSession)
        if (recordTombstone && old != null) {
            revokedMigrationTargetAliases = old.targetAliases
            revokedMigrationUntilMs = clockMs() + REVOKED_MIGRATION_GRACE_MS
            val currentAttached = attachedSession
            if (currentAttached != null && currentAttached !== old.sourceSession &&
                matchesPlannedTarget(currentAttached, old)
            ) {
                markRevokedMigrationSession(currentAttached)
            }
        }
    }

    private fun markRevokedMigrationSession(session: CastSession) {
        revokedMigrationSessions.removeAll { it.get() == null || it.get() === session }
        revokedMigrationSessions.add(WeakReference(session))
        while (revokedMigrationSessions.size > MAX_ENDED_SESSION_HISTORY) revokedMigrationSessions.removeAt(0)
    }

    private fun clearRevokedMigrationSession(session: CastSession) {
        revokedMigrationSessions.removeAll { it.get() == null || it.get() === session }
    }

    private fun isRevokedMigrationSession(session: CastSession?): Boolean {
        if (session == null) return false
        revokedMigrationSessions.removeAll { it.get() == null }
        if (revokedMigrationSessions.any { it.get() === session }) return true
        val revokedAliases = revokedMigrationTargetAliases ?: return false
        if (clockMs() > revokedMigrationUntilMs) {
            revokedMigrationTargetAliases = null
            revokedMigrationUntilMs = 0L
            return false
        }
        val deviceId = runCatching { session.castDevice?.deviceId }.getOrNull()?.trim().orEmpty()
        if (deviceId.isEmpty()) return false
        val matched = PhoneCastSpeakerState.routeMatchesAliases(deviceId, setOf(deviceId), revokedAliases)
        if (matched) markRevokedMigrationSession(session)
        return matched
    }

    private fun freshPlannedMigration(): PlannedMigration? {
        val planned = plannedMigration ?: return null
        if (planned.intentEpoch != intentEpoch || clockMs() - planned.createdAtMs > planned.deadlineMs) {
            revokePlannedMigration(recordTombstone = true)
            return null
        }
        return planned
    }

    private fun matchesPlannedTarget(session: CastSession?, planned: PlannedMigration): Boolean {
        if (session == null || session === planned.sourceSession) return false
        val deviceId = runCatching { session.castDevice?.deviceId }.getOrNull()?.trim().orEmpty()
        if (deviceId.isEmpty()) return false
        return PhoneCastSpeakerState.routeMatchesAliases(deviceId, setOf(deviceId), planned.targetAliases)
    }

    internal fun reconcileCurrentSession(trigger: ReconcileTrigger) {
        if (!active || unavailable) return
        val currentSession = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
        if (currentSession == null) {
            if (attachedSession != null || remoteClient != null) clearRemote()
            return
        }
        val currentClient = currentSession.remoteMediaClient
        val currentDeviceId = currentSession.castDevice?.deviceId

        if (currentSession === attachedSession && currentClient === remoteClient &&
            currentClient != null && (currentDeviceId == attachedDeviceId ||
                (attachedDeviceId == null && currentDeviceId != null))
        ) {
            if (attachedDeviceId == null && currentDeviceId != null) {
                attachedDeviceId = currentDeviceId
            }
            if (trigger == ReconcileTrigger.DEVICE_OR_APP_CHANGED) {
                captureCorrelatedTransition(allowResumeInitialLoad = true)
                if (statusResolvedGeneration == attachmentGeneration &&
                    loadedUri != null && currentClient.mediaStatus == null
                ) {
                    runCatching { currentClient.requestStatus() }
                }
            }
            onPlaybackChanged()
            return
        }

        if (currentClient == null) {
            val plannedBeforeNull = freshPlannedMigration()
            val unrelatedDuringMigration = plannedBeforeNull != null &&
                currentSession !== plannedBeforeNull.sourceSession &&
                !matchesPlannedTarget(currentSession, plannedBeforeNull)
            if (unrelatedDuringMigration) {
                revokePlannedMigration(recordTombstone = true, rejectedSession = currentSession)
            }
            if (!unrelatedDuringMigration && !isRevokedMigrationSession(currentSession)) {
                captureCorrelatedTransition(allowResumeInitialLoad = true)
            }
            cancelStatusAttempt()
            cancelPlaybackCommand()
            cancelStopTimer?.invoke()
            cancelStopTimer = null
            requestGeneration += 1
            attachmentGeneration += 1
            receiverPlayPending = false
            pendingStop = false
            receiverLoadAwaitingFormat = null
            unconfirmedStop = false
            receiverLoadLease?.close()
            receiverLoadLease = null
            remoteClient?.let { old -> remoteCallback?.let(old::unregisterCallback) }
            remoteClient = null
            remoteCallback = null
            loadedUri = null
            loadedStationId = null
            resetNowPlayingDelivery()
            receiverLoadUri = null
            receiverLoadStationId = null
            receiverLoadMigrationOpId = null
            statusResolvedGeneration = null
            statusFailedGeneration = null
            passiveResumeAttachment = false
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            explicitPlayRequestedGeneration = null
            if (currentSession !== attachedSession) {
                attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
                attachedSession = currentSession
                runCatching { currentSession.addCastListener(castListener) }
            }
            attachedDeviceId = currentDeviceId
            onPlaybackChanged()
            return
        }

        val planned = freshPlannedMigration()
        if (planned != null && currentSession !== planned.sourceSession) {
            if (matchesPlannedTarget(currentSession, planned)) {
                attach(currentSession, authSource = LoadAuthSource.CORRELATED_TRANSITION, matchedMigration = planned)
            } else {
                revokePlannedMigration(recordTombstone = true, rejectedSession = currentSession)
                attach(currentSession, authSource = LoadAuthSource.NONE)
            }
            return
        }
        if (isRevokedMigrationSession(currentSession)) {
            attach(currentSession, authSource = LoadAuthSource.NONE)
            return
        }
        val preservedSameSessionAuth =
            if (currentSession === attachedSession && loadedUri == null && receiverLoadUri == null) {
                currentStatusAttempt?.takeIf {
                    it.attachmentGeneration == attachmentGeneration &&
                        (it.authSource == LoadAuthSource.USER_SELECTED_RECEIVER ||
                            it.authSource == LoadAuthSource.EXPLICIT_USER_ACTION)
                }?.authSource ?: if (initialLoadAllowedGeneration == attachmentGeneration) {
                    LoadAuthSource.USER_SELECTED_RECEIVER
                } else null
            } else null
        captureCorrelatedTransition(allowResumeInitialLoad = true)
        val transition = freshCorrelatedTransition()
        val authSource = preservedSameSessionAuth ?: if (transition != null && transition.allowResumeInitialLoad) {
            LoadAuthSource.CORRELATED_TRANSITION
        } else LoadAuthSource.NONE
        PhoneDiagnosticLog.record(
            "Cast",
            "reconcile trigger=$trigger sameSession=${currentSession === attachedSession} auth=$authSource"
        )
        attach(currentSession, authSource = authSource)
    }

    /** Called when the existing StreamingRadioService queue advances or its active item changes. */
    fun onLocalPlaybackChanged() {
        syncObservedLocalTracks()
        if (!mayLoadForSession) return
        if (currentStatusAttempt?.attachmentGeneration == attachmentGeneration ||
            statusResolvedGeneration != attachmentGeneration
        ) return

        val explicitStation = explicitStationSelection
        if (explicitStation != null) {
            if (currentStation()?.channelId != explicitStation) return
            explicitStationSelection = null
            loadCurrentStation(explicitAction = true)
            onPlaybackChanged()
            return
        }
        val target = explicitQueueTarget
        if (explicitQueueNavigationPending) {
            val currentTarget = playbackTarget() ?: return
            if (currentTarget == target) return
            explicitQueueNavigationPending = false
            explicitQueueTarget = null
            loadCurrentStation(explicitAction = true)
            onPlaybackChanged()
            return
        }
        val waiting = receiverLoadAwaitingFormat
        if (waiting != null) {
            if (waiting == playbackTarget()) {
                loadCurrentStation()
                return
            }
            receiverLoadAwaitingFormat = null
        }
        if (initialLoadAllowedGeneration == attachmentGeneration ||
            recoveryLoadAllowedGeneration == attachmentGeneration
        ) {
            loadCurrentStation()
        }
    }

    fun onExplicitStationSelection(stationId: String, wantPlay: Boolean = false) {
        val currentLocalStationId = localController()?.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
        if (currentLocalStationId != stationId) {
            markCurrentLocalTracksStale()
        }
        cancelPlaybackCommand()
        intentEpoch += 1
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        failedUri = null
        mayLoadForSession = true
        receiverLoadAwaitingFormat = null
        explicitStationSelection = stationId
        explicitQueueTarget = null
        explicitQueueNavigationPending = false
        if (wantPlay) {
            explicitPlayRequestedGeneration = attachmentGeneration
        }
        ensureStatusAttemptForExplicitAction(requestedPlayState = if (wantPlay) true else null)
        onPlaybackChanged()
    }

    fun onExplicitQueueNavigation() {
        markCurrentLocalTracksStale()
        cancelPlaybackCommand()
        intentEpoch += 1
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        failedUri = null
        mayLoadForSession = true
        receiverLoadAwaitingFormat = null
        explicitStationSelection = null
        explicitQueueNavigationPending = true
        explicitQueueTarget = playbackTarget()
        ensureStatusAttemptForExplicitAction(requestedPlayState = null)
        onPlaybackChanged()
    }

    internal fun isAwaitingFormat(): Boolean = receiverLoadAwaitingFormat != null

    private fun selectedAudioFormat(tracks: androidx.media3.common.Tracks?): androidx.media3.common.Format? =
        tracks?.groups.orEmpty().firstNotNullOfOrNull { group ->
            (0 until group.length).firstNotNullOfOrNull { index ->
                group.getTrackFormat(index)
                    .takeIf { group.isTrackSelected(index) && it.sampleMimeType?.startsWith("audio/") == true }
            }
        }

    private fun markCurrentLocalTracksStale() {
        val currentTracks = localController()?.currentTracks
        if (selectedAudioFormat(currentTracks) != null) {
            staleLocalTracks = currentTracks
        }
    }

    private fun syncObservedLocalTracks() {
        val local = localController() ?: return
        val currentTarget = playbackTarget()
        val currentTracks: androidx.media3.common.Tracks? = local.currentTracks
        val previousTarget = lastObservedLocalTarget
        val previousTracks = lastObservedLocalTracks
        if (currentTarget != null && previousTarget != null && currentTarget != previousTarget) {
            if (selectedAudioFormat(previousTracks) != null) {
                staleLocalTracks = previousTracks
            }
        }
        val stale = staleLocalTracks
        if (stale != null) {
            val currentStationId = currentTarget?.mediaId?.let(RadioStation::parseChannelId)
            val hubSnapshot = com.impostorlabs.streamingradio.playback.LivePlaybackHub.snapshot()
            val hubConfirmedForTarget = currentStationId != null &&
                hubSnapshot.activeChannelId == currentStationId &&
                hubSnapshot.audioSpecs != null
            val tracksResetOrReplaced = currentTracks == null ||
                currentTracks.groups.isEmpty() ||
                currentTracks != stale
            if (tracksResetOrReplaced || hubConfirmedForTarget) {
                staleLocalTracks = null
            }
        }
        lastObservedLocalTarget = currentTarget
        lastObservedLocalTracks = currentTracks
    }

    internal fun pendingTargetStationId(): String? {
        if (!mayLoadForSession || currentStatusAttempt?.attachmentGeneration == attachmentGeneration ||
            statusResolvedGeneration != attachmentGeneration
        ) return null
        val busStation = com.impostorlabs.streamingradio.playback.LivePlaybackHub.snapshot().activeChannelId
        val navigatedStation = if (explicitQueueNavigationPending) {
            val previousId = explicitQueueTarget?.mediaId?.let(RadioStation::parseChannelId)
            busStation?.takeIf { it != previousId }
                ?: currentStation()?.channelId?.takeIf { it != previousId }
        } else null
        return receiverLoadStationId
            ?: receiverLoadAwaitingFormat?.mediaId?.let(RadioStation::parseChannelId)
            ?: explicitStationSelection
            ?: navigatedStation
    }

    private fun resolvedItemUri(
        item: androidx.media3.common.MediaItem?,
        stationId: String?
    ): String? = item?.localConfiguration?.uri?.toString()
        ?: stationId?.let { id ->
            currentStation()?.takeIf { it.channelId == id }?.streamUri
                ?: stationById(id)?.streamUri
        }

    private fun playbackTarget(): PlaybackTarget? = localController()?.currentMediaItem?.let {
        val stationId = RadioStation.parseChannelId(it.mediaId)
        PlaybackTarget(it.mediaId, resolvedItemUri(it, stationId))
    }

    fun isCasting(): Boolean = remoteClient != null && loadedUri != null
    internal fun activeLoadedUri(): String? = loadedUri
    internal fun activeLoadedStationId(): String? = loadedStationId

    /** Only receiver-confirmed playback may contribute to listening duration. */
    internal fun confirmedPlayingStationId(): String? {
        val client = remoteClient ?: return null
        val session = attachedSession ?: return null
        if (!active || !session.isConnected || session === userEndedSession ||
            statusResolvedGeneration != attachmentGeneration || !isCurrentActiveAttachment(client) ||
            receiverLoadUri != null || receiverLoadAwaitingFormat != null ||
            pendingStop || unconfirmedStop || receiverPlayPending ||
            explicitStationSelection != null || explicitQueueNavigationPending ||
            migrationPlaybackCommandInFlight || freshPlannedMigration() != null
        ) return null
        val stationId = loadedStationId?.takeIf { it.isNotBlank() } ?: return null
        val uri = loadedUri ?: return null
        if (client.mediaStatus?.playerState != MediaStatus.PLAYER_STATE_PLAYING) return null
        val info = client.mediaInfo ?: return null
        if (!isOwnedRemoteMedia(client, info) || info.contentId != uri ||
            info.customData?.optString(CUSTOM_STATION_ID) != stationId
        ) return null
        return stationId
    }

    /** True when an empty/owned receiver can retry a failed load through an explicit Play action. */
    fun canRetryCast(): Boolean {
        val client = remoteClient ?: return false
        if (!active || failedUri == null || !mayLoadForSession ||
            receiverLoadUri != null || pendingStop || receiverPlayPending || remoteInPlayMode()
        ) return false
        if (statusResolvedGeneration != attachmentGeneration) return false
        val info = client.mediaInfo
        if (info != null && !isOwnedRemoteMedia(client, info)) return false
        return isCurrentActiveAttachment(client)
    }

    /**
     * True when connected to our own Cast receiver session (even while idle/empty before the first
     * station is loaded, or while initial receiver status is still resolving) and not blocked by
     * foreign media. Routes explicit Play and station taps straight to Cast with zero local speaker bleed.
     */
    fun hasOwnableCastSession(): Boolean {
        val client = remoteClient ?: return false
        if (!active || !isCurrentActiveAttachment(client)) return false
        if (attachedSession === userEndedSession) return false
        if (statusResolvedGeneration != attachmentGeneration) {
            if (currentStatusAttempt?.attachmentGeneration == attachmentGeneration) return true
            return statusFailedGeneration == attachmentGeneration &&
                mayLoadForSession &&
                client.mediaInfo == null
        }
        val info = client.mediaInfo
        val hasSession = runCatching { client.hasMediaSession() }.getOrDefault(false)
        if ((info != null || hasSession) && !isOwnedRemoteMedia(client, info)) return false
        return loadedUri != null || mayLoadForSession || failedUri != null
    }

    fun isRemotePlaying(): Boolean =
        if (receiverLoadUri != null || pendingStop || receiverPlayPending ||
            (receiverLoadAwaitingFormat != null && loadedUri != null)
        ) remoteShouldPlay else remoteInPlayMode()

    internal fun isSessionStatusConfirmed(session: CastSession, client: RemoteMediaClient): Boolean =
        attachedSession === session &&
            remoteClient === client &&
            statusResolvedGeneration == attachmentGeneration

    internal fun isSessionStatusFailed(session: CastSession, client: RemoteMediaClient): Boolean =
        attachedSession === session &&
            remoteClient === client &&
            statusFailedGeneration == attachmentGeneration

    internal fun isOwnedRemoteMedia(client: RemoteMediaClient, info: MediaInfo? = client.mediaInfo): Boolean =
        PhoneCastPolicy.ownsRemoteMedia(info?.customData?.optString(CUSTOM_OWNER))

    internal fun sendNowPlayingUpdate(payload: NowPlayingCastPayload?) {
        if (!active || !isCasting() || receiverLoadUri != null || pendingStop) return
        val stationId = loadedStationId ?: return
        if (payload != null && payload.stationId != stationId) return
        val session = attachedSession ?: return
        if (session.isDisconnected || session === userEndedSession) return
        val onlineArt = isOnlineArtworkEnabled()
        val effectivePayload = payload ?: if (!onlineArt) {
            val info = remoteClient?.mediaInfo ?: return
            if (!PhoneCastPolicy.ownsRemoteMedia(info.customData?.optString(CUSTOM_OWNER)) ||
                info.customData?.optString(CUSTOM_STATION_ID) != stationId
            ) return
            val metadata = info.metadata
            NowPlayingCastPayload(
                stationId = stationId,
                stationName = info.customData?.optString(CUSTOM_STATION_NAME)?.takeIf { it.isNotBlank() }
                    ?: metadata?.getString(MediaMetadata.KEY_SUBTITLE)
                    ?: stationId,
                title = metadata?.getString(MediaMetadata.KEY_TITLE),
                artist = metadata?.getString(MediaMetadata.KEY_ARTIST),
                subtitle = metadata?.getString(MediaMetadata.KEY_ALBUM_TITLE),
                artworkUrl = null,
                streamQuality = info.customData?.optString(CUSTOM_STREAM_QUALITY),
                artworkExplicitlyCleared = true
            )
        } else return
        val sanitized = (if (onlineArt) effectivePayload else effectivePayload.copy(
            artworkUrl = null,
            artworkExplicitlyCleared = true
        )).let { base ->
            val token = activeOwnerToken
            if (token != null && base.ownerToken == null) base.copy(ownerToken = token) else base
        }
        val json = sanitized.toJson()
        if (inFlightNowPlayingJson != null) {
            queuedNowPlayingPayload = sanitized.takeUnless { json == inFlightNowPlayingJson }
            return
        }
        if (!metadataDeliveryUncertain && json == lastSentNowPlayingJson) return
        cancelMetadataRetryTimer?.invoke()
        cancelMetadataRetryTimer = null
        val generation = metadataGeneration
        val attachment = attachmentGeneration
        val uri = loadedUri
        val token = ++metadataSendToken
        inFlightNowPlayingJson = json
        metadataDeliveryUncertain = true
        fun isCurrentDelivery(): Boolean =
            active && attachedSession === session && attachmentGeneration == attachment &&
                metadataGeneration == generation && metadataSendToken == token &&
                loadedStationId == stationId && loadedUri == uri &&
                receiverLoadUri == null && inFlightNowPlayingJson == json

        fun finishDelivery(succeeded: Boolean) {
            cancelMetadataTimer?.invoke()
            cancelMetadataTimer = null
            inFlightNowPlayingJson = null
            val next = queuedNowPlayingPayload
            queuedNowPlayingPayload = null
            if (succeeded) {
                metadataRetryCount = 0
                if (next != null) sendNowPlayingUpdate(next)
                return
            }
            // Newer queued metadata supersedes the failed attempt immediately.
            if (next != null) {
                metadataRetryCount = 0
                sendNowPlayingUpdate(next)
                return
            }
            if (metadataRetryCount < 3) {
                metadataRetryCount += 1
                val delayMs = 1_000L shl (metadataRetryCount - 1)
                cancelMetadataRetryTimer = scheduleDelayed(delayMs) {
                    cancelMetadataRetryTimer = null
                    if (active && attachedSession === session &&
                        attachmentGeneration == attachment &&
                        metadataGeneration == generation &&
                        loadedStationId == stationId && loadedUri == uri &&
                        receiverLoadUri == null && !pendingStop &&
                        inFlightNowPlayingJson == null &&
                        metadataDeliveryUncertain
                    ) {
                        sendNowPlayingUpdate(sanitized)
                    }
                }
            }
        }

        try {
            cancelMetadataTimer = scheduleDelayed(METADATA_SEND_TIMEOUT_MS) {
                if (isCurrentDelivery()) finishDelivery(succeeded = false)
            }
            if (!isCurrentDelivery()) return
            // A missing result is still bounded by the delivery watchdog.
            @Suppress("UNCHECKED_CAST", "USELESS_CAST")
            val pending = session.sendMessage(NOW_PLAYING_NAMESPACE, json) as Any? as
                com.google.android.gms.common.api.PendingResult<com.google.android.gms.common.api.Status>?
            pending?.setResultCallback { result ->
                if (!isCurrentDelivery()) return@setResultCallback
                val ok = result.status.isSuccess
                if (ok) {
                    lastSentNowPlayingJson = json
                    metadataDeliveryUncertain = false
                }
                finishDelivery(succeeded = ok)
            }
        } catch (error: RuntimeException) {
            if (isCurrentDelivery()) finishDelivery(succeeded = false)
            android.util.Log.w("PhoneCastController", "Cast metadata delivery failed", error)
        }
    }

    private fun resetNowPlayingDelivery() {
        metadataGeneration += 1
        cancelMetadataTimer?.invoke()
        cancelMetadataTimer = null
        cancelMetadataRetryTimer?.invoke()
        cancelMetadataRetryTimer = null
        inFlightNowPlayingJson = null
        queuedNowPlayingPayload = null
        metadataDeliveryUncertain = false
        metadataRetryCount = 0
        lastSentNowPlayingJson = null
    }

    private fun remoteInPlayMode(): Boolean = when (remoteClient?.mediaStatus?.playerState) {
        MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_BUFFERING -> true
        else -> false
    }

    fun toggleRemotePlayback() {
        val client = remoteClient ?: return
        if (!active) return
        val currentlyPlaying = isRemotePlaying()
        val desiredPlay = !currentlyPlaying
        if (statusResolvedGeneration != attachmentGeneration) {
            if (!desiredPlay) {
                cancelPlaybackCommand()
                intentEpoch += 1
                correlatedTransition = null
                recoveryLoadAllowedGeneration = null
            }
            ensureStatusAttemptForExplicitAction(requestedPlayState = desiredPlay)
            onPlaybackChanged()
            return
        }
        if (!mayLoadForSession && loadedUri == null && failedUri == null) return
        if (receiverLoadUri != null || pendingStop || (receiverLoadAwaitingFormat != null && loadedUri != null)) {
            remoteShouldPlay = !remoteShouldPlay
            if (!remoteShouldPlay) {
                correlatedTransition = null
                recoveryLoadAllowedGeneration = null
            }
            if (!remoteShouldPlay && receiverLoadUri == null && !pendingStop && remoteInPlayMode()) {
                client.pause()
            }
            onPlaybackChanged()
            return
        }
        if (receiverLoadAwaitingFormat != null && loadedUri == null) {
            if (desiredPlay) {
                explicitPlayRequestedGeneration = attachmentGeneration
                remoteShouldPlay = true
            } else {
                explicitPlayRequestedGeneration = null
                remoteShouldPlay = false
            }
            onPlaybackChanged()
            return
        }
        val remoteInfo = client.mediaInfo
        if (remoteInfo != null && !isOwnedRemoteMedia(client, remoteInfo)) return
        if (loadedUri == null) {
            if (desiredPlay && (failedUri != null || mayLoadForSession)) {
                failedUri = null
                mayLoadForSession = true
                explicitPlayRequestedGeneration = attachmentGeneration
                loadCurrentStation(forceReload = true, explicitAction = true)
                onPlaybackChanged()
            }
            return
        }
        if (remoteInPlayMode() || receiverPlayPending) {
            cancelPlaybackCommand()
            intentEpoch += 1
            correlatedTransition = null
            clearPlannedMigrationState()
            recoveryLoadAllowedGeneration = null
            receiverPlayPending = false
            remoteShouldPlay = false
            client.pause()
            Unit
        } else {
            remoteShouldPlay = true
            val local = localController() ?: run {
                remoteShouldPlay = false
                onPlaybackChanged()
                return
            }
            val item = local.currentMediaItem
            val itemStation = item?.mediaId?.let(RadioStation::parseChannelId)
            val matches = itemStation == loadedStationId && currentStation()?.channelId == itemStation &&
                resolvedItemUri(item, itemStation) == loadedUri
            val unloaded = client.mediaStatus == null || client.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_IDLE
            if (local.playWhenReady && item == null) {
                remoteShouldPlay = false
                onPlaybackChanged()
                return
            }
            val localNeedsExactItemRecovery = local.playWhenReady && matches
            if (unloaded || localNeedsExactItemRecovery) {
                failedUri = null
                explicitPlayRequestedGeneration = attachmentGeneration
                loadCurrentStation(forceReload = true, explicitAction = true)
                onPlaybackChanged()
                return
            }
            issuePlaybackCommand(client, attachmentGeneration, wantPlay = true)
        }
        onPlaybackChanged()
    }

    private fun ensureStatusAttemptForExplicitAction(requestedPlayState: Boolean?) {
        val client = remoteClient ?: return
        if (statusResolvedGeneration == attachmentGeneration) return
        statusFailedGeneration = null
        val existing = currentStatusAttempt
        if (existing != null && existing.attachmentGeneration == attachmentGeneration) {
            existing.intentEpoch = intentEpoch
            existing.authSource = LoadAuthSource.EXPLICIT_USER_ACTION
            if (requestedPlayState != null) existing.requestedPlayState = requestedPlayState
            return
        }
        requestInitialReceiverStatus(
            client = client,
            generation = attachmentGeneration,
            authSource = LoadAuthSource.EXPLICIT_USER_ACTION,
            requestedPlayState = requestedPlayState
        )
    }

    private fun captureCorrelatedTransition(allowResumeInitialLoad: Boolean) {
        if (attachedSession != null && attachedSession === userEndedSession) return
        val uri = receiverLoadUri ?: loadedUri ?: return
        val stationId = receiverLoadStationId ?: loadedStationId
        val shouldPlay = isRemotePlaying() || remoteShouldPlay
        val existing = freshCorrelatedTransition()
        if (existing != null && existing.intentEpoch == intentEpoch) {
            correlatedTransition = existing.copy(
                uri = uri,
                stationId = stationId ?: existing.stationId,
                shouldPlay = shouldPlay,
                allowResumeInitialLoad = existing.allowResumeInitialLoad || allowResumeInitialLoad
            )
            return
        }
        correlatedTransition = CorrelatedTransition(
            sourceSession = attachedSession,
            uri = uri,
            stationId = stationId,
            shouldPlay = shouldPlay,
            intentEpoch = intentEpoch,
            createdAtMs = clockMs(),
            allowResumeInitialLoad = allowResumeInitialLoad
        )
    }

    private fun freshCorrelatedTransition(): CorrelatedTransition? {
        val transition = correlatedTransition ?: return null
        if (transition.intentEpoch != intentEpoch || clockMs() - transition.createdAtMs > TRANSFER_TTL_MS) {
            correlatedTransition = null
            return null
        }
        return transition
    }

    private fun cancelStatusAttempt() {
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        currentStatusAttempt = null
        statusAttemptToken += 1
    }

    private fun attach(
        session: CastSession,
        authSource: LoadAuthSource = LoadAuthSource.NONE,
        matchedMigration: PlannedMigration? = null,
        passiveResume: Boolean = false
    ) {
        if (!active) return
        if (session === userEndedSession) userEndedSession = null
        cancelStatusAttempt()
        receiverPlayPending = false
        pendingStop = false
        receiverLoadAwaitingFormat = null
        staleLocalTracks = null
        unconfirmedStop = false
        receiverLoadLease?.close()
        receiverLoadLease = null
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        if (attachedSession !== session) {
            attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
            attachedSession = session
            runCatching { session.addCastListener(castListener) }
        }
        attachedDeviceId = session.castDevice?.deviceId
        val client = session.remoteMediaClient ?: run {
            clearRemote()
            return
        }
        remoteClient = client
        loadedUri = null
        loadedStationId = null
        activeOwnerToken = null
        if (issuedOwnerToken?.matchesSession(session) != true) {
            issuedOwnerToken = null
        }
        resetNowPlayingDelivery()
        receiverLoadUri = null
        receiverLoadStationId = null
        cancelPlaybackCommand()
        cancelStopTimer?.invoke()
        cancelStopTimer = null
        requestGeneration += 1
        attachmentGeneration += 1
        plannedMigrationAttachmentGeneration = if (matchedMigration != null) attachmentGeneration else null
        confirmedMigrationAttachmentGeneration = null
        migrationPlaybackTarget = null
        migrationPlaybackCommandInFlight = false
        mayLoadForSession = authSource == LoadAuthSource.USER_SELECTED_RECEIVER ||
            authSource == LoadAuthSource.CORRELATED_TRANSITION ||
            authSource == LoadAuthSource.EXPLICIT_USER_ACTION
        failedUri = null
        remoteShouldPlay = remoteInPlayMode()
        val statusGeneration = attachmentGeneration
        statusResolvedGeneration = null
        statusFailedGeneration = null
        passiveResumeAttachment = passiveResume
        initialLoadAllowedGeneration = null
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        explicitStationSelection = null
        explicitQueueNavigationPending = false
        explicitQueueTarget = null
        remoteCallback = object : Callback() {
            override fun onMetadataUpdated() {
                onStatusUpdated()
            }

            override fun onStatusUpdated() {
                if (!active || remoteClient !== client || attachmentGeneration != statusGeneration) return
                val attempt = currentStatusAttempt
                if (attempt != null && attempt.attachmentGeneration == statusGeneration) {
                    attempt.callbackObserved = true
                    if (attempt.resultSucceeded) resolveInitialReceiverStatus(client, attempt)
                } else if (statusFailedGeneration == statusGeneration &&
                    statusResolvedGeneration != statusGeneration &&
                    mayLoadForSession
                ) {
                    statusFailedGeneration = null
                    requestInitialReceiverStatus(
                        client = client,
                        generation = statusGeneration,
                        authSource = LoadAuthSource.USER_SELECTED_RECEIVER
                    )
                }
                if (statusResolvedGeneration == statusGeneration) {
                    val status = client.mediaStatus
                    val statusSummary = "state=${status?.playerState} idle=${status?.idleReason} cmds=${status?.supportedMediaCommands}"
                    if (statusSummary != lastLoggedRemoteStatus) {
                        lastLoggedRemoteStatus = statusSummary
                        PhoneDiagnosticLog.record("CastStatus", statusSummary)
                    }
                    val receiverIdle = status?.playerState == MediaStatus.PLAYER_STATE_IDLE ||
                        (status == null && client.mediaInfo == null &&
                            runCatching { !client.hasMediaSession() }.getOrDefault(false))
                    val recoverableTransferIdle = status == null ||
                        status.idleReason == MediaStatus.IDLE_REASON_NONE ||
                        status.idleReason == MediaStatus.IDLE_REASON_INTERRUPTED
                    if (unconfirmedStop && receiverLoadUri == null && !pendingStop && receiverIdle &&
                        status?.idleReason != MediaStatus.IDLE_REASON_ERROR
                    ) {
                        loadedUri = null
                        loadedStationId = null
                        remoteShouldPlay = false
                    } else {
                        val transition = freshCorrelatedTransition()
                        if (transition != null && transition.allowResumeInitialLoad &&
                            isCurrentActiveAttachment(client) && receiverLoadUri == null &&
                            !pendingStop && receiverIdle && recoverableTransferIdle
                        ) {
                            loadedUri = null
                            loadedStationId = null
                            mayLoadForSession = true
                            recoveryLoadAllowedGeneration = statusGeneration
                            loadCurrentStation()
                        } else {
                            adoptOwnedRemoteMedia(client, requestGeneration)
                            if (relinquishForeignRemoteMedia(client)) unconfirmedStop = false
                        }
                    }
                    observePlaybackCommand()
                    if (receiverLoadUri == null && !pendingStop && receiverLoadAwaitingFormat == null &&
                        loadedUri != null && status != null
                    ) {
                        val state = status.playerState
                        if (state == MediaStatus.PLAYER_STATE_IDLE && status.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                            if (!unconfirmedStop) {
                                val uri = loadedUri
                                val stationId = loadedStationId
                                val resumePhone = remoteShouldPlay || receiverPlayPending
                                cancelPlaybackCommand()
                                failedUri = uri
                                correlatedTransition = null
                                recoveryLoadAllowedGeneration = null
                                revokePlannedMigration(recordTombstone = false)
                                remoteShouldPlay = resumePhone
                                onMessage("Could not play this station on the Cast device.")
                                // ERROR is recoverable on our receiver. STOP cancels its retry
                                // work; only its successful acknowledgment permits phone audio.
                                if (uri != null && stationId != null) {
                                    stopOldRemoteThenResumeLocal(client, uri, stationId, handoffLease())
                                } else {
                                    remoteShouldPlay = false
                                    unconfirmedStop = true
                                }
                            }
                        } else if (!receiverPlayPending) {
                            receiverPlayPending = false
                            remoteShouldPlay = remoteInPlayMode()
                        }
                    }
                    reconcileMigrationPlayback(client)
                }
                onPlaybackChanged()
            }
        }.also(client::registerCallback)
        PhoneDiagnosticLog.record(
            "Cast",
            "attach gen=$statusGeneration auth=$authSource device=${PhoneDiagnosticLog.redactIdentity(session.castDevice?.friendlyName)}"
        )
        requestInitialReceiverStatus(client, statusGeneration, authSource)
        onPlaybackChanged()
    }

    private fun requestInitialReceiverStatus(
        client: RemoteMediaClient,
        generation: Int,
        authSource: LoadAuthSource,
        retryCount: Int = 0,
        requestedPlayState: Boolean? = null
    ) {
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        val token = ++statusAttemptToken
        val attempt = StatusAttempt(
            attachmentGeneration = generation,
            attemptToken = token,
            intentEpoch = intentEpoch,
            authSource = authSource,
            retryCount = retryCount,
            requestedPlayState = requestedPlayState
        )
        currentStatusAttempt = attempt
        PhoneDiagnosticLog.record("Cast", "requestStatus gen=$generation auth=$authSource retry=$retryCount")
        val request = try {
            client.requestStatus()
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Initial Cast status request failed", error)
            PhoneDiagnosticLog.record("Cast", "requestStatusError gen=$generation")
            handleStatusRequestFailure(client, attempt)
            return
        }
        try {
            cancelStatusTimer = scheduleDelayed(STATUS_REQUEST_TIMEOUT_MS) {
                val activeAttempt = currentStatusAttempt ?: return@scheduleDelayed
                if (!active || remoteClient !== client || attachmentGeneration != generation ||
                    activeAttempt.attemptToken != token || activeAttempt.resultSucceeded
                ) return@scheduleDelayed
                PhoneDiagnosticLog.record(
                    "Cast",
                    "requestStatusTimeout gen=$generation cb=${activeAttempt.callbackObserved} retry=${activeAttempt.retryCount}"
                )
                if (activeAttempt.callbackObserved) {
                    resolveInitialReceiverStatus(client, activeAttempt)
                } else if (activeAttempt.retryCount < MAX_STATUS_RETRIES &&
                    activeAttempt.authSource != LoadAuthSource.NONE
                ) {
                    requestInitialReceiverStatus(
                        client = client,
                        generation = generation,
                        authSource = activeAttempt.authSource,
                        retryCount = activeAttempt.retryCount + 1,
                        requestedPlayState = activeAttempt.requestedPlayState
                    )
                } else {
                    handleStatusRequestFailure(client, activeAttempt)
                }
            }
            request.setResultCallback { result ->
                val current = currentStatusAttempt
                if (!active || remoteClient !== client || attachmentGeneration != generation ||
                    current == null || current.attemptToken != token
                ) return@setResultCallback
                cancelStatusTimer?.invoke()
                cancelStatusTimer = null
                if (!result.status.isSuccess) {
                    PhoneDiagnosticLog.record(
                        "Cast",
                        "requestStatusFailed gen=$generation code=${result.status.statusCode}"
                    )
                    handleStatusRequestFailure(client, current)
                    return@setResultCallback
                }
                current.resultSucceeded = true
                if (current.callbackObserved) resolveInitialReceiverStatus(client, current)
                else scheduleMissingCallbackWatchdog(client, current)
            }
        } catch (error: RuntimeException) {
            if (currentStatusAttempt?.attemptToken == token) {
                android.util.Log.w("PhoneCastController", "Initial Cast status callback failed", error)
                PhoneDiagnosticLog.record("Cast", "requestStatusCallbackError gen=$generation")
                handleStatusRequestFailure(client, attempt)
            }
        }
    }

    private fun handleStatusRequestFailure(client: RemoteMediaClient, attempt: StatusAttempt) {
        if (currentStatusAttempt?.attemptToken != attempt.attemptToken) return
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        val canRetry = attempt.retryCount < MAX_STATUS_RETRIES && (
            attempt.authSource == LoadAuthSource.USER_SELECTED_RECEIVER ||
                attempt.authSource == LoadAuthSource.EXPLICIT_USER_ACTION ||
                (attempt.authSource == LoadAuthSource.CORRELATED_TRANSITION &&
                    freshCorrelatedTransition()?.allowResumeInitialLoad == true)
            )
        if (canRetry) {
            val expectedGeneration = attempt.attachmentGeneration
            val expectedToken = attempt.attemptToken
            cancelStatusTimer = scheduleDelayed(STATUS_RETRY_DELAY_MS) {
                val activeAttempt = currentStatusAttempt ?: return@scheduleDelayed
                if (!active || remoteClient !== client || attachmentGeneration != expectedGeneration ||
                    activeAttempt.attemptToken != expectedToken
                ) return@scheduleDelayed
                requestInitialReceiverStatus(
                    client = client,
                    generation = expectedGeneration,
                    authSource = activeAttempt.authSource,
                    retryCount = activeAttempt.retryCount + 1,
                    requestedPlayState = activeAttempt.requestedPlayState
                )
            }
            return
        }
        currentStatusAttempt = null
        if (passiveResumeAttachment &&
            attempt.authSource == LoadAuthSource.NONE &&
            attachedSession != null &&
            client.mediaStatus == null &&
            client.mediaInfo == null
        ) {
            PhoneDiagnosticLog.record(
                "Cast",
                "discardUnresponsiveResumedSession gen=${attempt.attachmentGeneration}"
            )
            runCatching { castContext.sessionManager.endCurrentSession(false) }
            clearRemote()
            return
        }
        statusFailedGeneration = attempt.attachmentGeneration
        onPlaybackChanged()
        onMessage("Could not check the Cast device. Reconnect to retry.")
    }

    private fun scheduleMissingCallbackWatchdog(client: RemoteMediaClient, attempt: StatusAttempt) {
        cancelStatusTimer?.invoke()
        val expectedGeneration = attempt.attachmentGeneration
        val expectedToken = attempt.attemptToken
        cancelStatusTimer = scheduleDelayed(STATUS_WATCHDOG_MS) {
            val activeAttempt = currentStatusAttempt ?: return@scheduleDelayed
            if (!active || remoteClient !== client || attachmentGeneration != expectedGeneration ||
                activeAttempt.attemptToken != expectedToken || activeAttempt.callbackObserved
            ) return@scheduleDelayed
            if (activeAttempt.retryCount < MAX_STATUS_RETRIES) {
                requestInitialReceiverStatus(
                    client = client,
                    generation = expectedGeneration,
                    authSource = activeAttempt.authSource,
                    retryCount = activeAttempt.retryCount + 1,
                    requestedPlayState = activeAttempt.requestedPlayState
                )
            } else {
                resolveInitialReceiverStatus(client, activeAttempt)
            }
        }
    }

    private fun isCurrentActiveAttachment(client: RemoteMediaClient): Boolean {
        val session = attachedSession ?: return false
        if (session.isDisconnected) return false
        if (session.remoteMediaClient !== client) return false
        val managerSession = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
        if (managerSession != null && managerSession !== session) return false
        return true
    }

    private fun resolveInitialReceiverStatus(client: RemoteMediaClient, attempt: StatusAttempt) {
        if (!active || remoteClient !== client || attachmentGeneration != attempt.attachmentGeneration ||
            currentStatusAttempt?.attemptToken != attempt.attemptToken
        ) return
        cancelStatusTimer?.invoke()
        cancelStatusTimer = null
        currentStatusAttempt = null
        if (!isCurrentActiveAttachment(client)) return
        val epochValid = attempt.intentEpoch == intentEpoch
        val effectiveAuth = when {
            !epochValid -> LoadAuthSource.NONE
            attempt.authSource == LoadAuthSource.CORRELATED_TRANSITION -> {
                val transition = freshCorrelatedTransition()
                if (transition != null && transition.allowResumeInitialLoad) {
                    LoadAuthSource.CORRELATED_TRANSITION
                } else LoadAuthSource.NONE
            }
            else -> attempt.authSource
        }
        val requestedPlay = if (epochValid) attempt.requestedPlayState else null
        attempt.requestedPlayState = null
        val statusSnapshot = try {
            client.mediaStatus
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Initial Cast status unavailable", error)
            PhoneDiagnosticLog.record("Cast", "resolveStatus error=statusUnavailable")
            return
        }
        val hasMedia = try {
            val hasActiveStatus = statusSnapshot != null &&
                statusSnapshot.playerState != MediaStatus.PLAYER_STATE_IDLE
            client.hasMediaSession() || hasActiveStatus || client.mediaInfo != null
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Initial Cast status unavailable", error)
            PhoneDiagnosticLog.record("Cast", "resolveStatus error=sessionUnavailable")
            return
        }
        PhoneDiagnosticLog.record(
            "Cast",
            "resolveStatus gen=$attachmentGeneration auth=$effectiveAuth hasMedia=$hasMedia " +
                "state=${statusSnapshot?.playerState} idle=${statusSnapshot?.idleReason} " +
                "hasInfo=${client.mediaInfo != null} owned=${isOwnedRemoteMedia(client)}"
        )
        val plannedForAttachment = freshPlannedMigration()?.takeIf {
            plannedMigrationAttachmentGeneration == attachmentGeneration
        }
        if (hasMedia) {
            if (plannedForAttachment != null) {
                val info = client.mediaInfo
                val matchingOwned = info != null && isOwnedRemoteMedia(client, info) &&
                    info.contentId == plannedForAttachment.uri &&
                    (plannedForAttachment.stationId == null ||
                        info.customData?.optString(CUSTOM_STATION_ID) == plannedForAttachment.stationId)
                if (matchingOwned) {
                    adoptOwnedRemoteMedia(client, requestGeneration)
                    if (loadedUri != null) {
                        val expectedPlay = plannedForAttachment.shouldPlay
                        if (expectedPlay != remoteInPlayMode()) {
                            if (expectedPlay) {
                                receiverPlayPending = true
                                remoteShouldPlay = true
                            } else remoteShouldPlay = false
                            issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = expectedPlay)
                        } else {
                            confirmPlannedMigrationComplete()
                            remoteShouldPlay = remoteInPlayMode()
                        }
                    }
                } else {
                    revokePlannedMigration(recordTombstone = false)
                    mayLoadForSession = false
                }
            } else {
                adoptOwnedRemoteMedia(client, requestGeneration)
                if (loadedUri != null) remoteShouldPlay = remoteInPlayMode()
            }
            if (loadedUri == null) {
                clearOwnerTokens()
            }
            statusResolvedGeneration = attachmentGeneration
            statusFailedGeneration = null
            val allowPauseLocal = effectiveAuth == LoadAuthSource.USER_SELECTED_RECEIVER ||
                effectiveAuth == LoadAuthSource.CORRELATED_TRANSITION
            if (allowPauseLocal && loadedUri != null && remoteInPlayMode()) {
                localController()?.takeIf { it.playWhenReady }?.pause()
            }
            if (loadedUri != null && requestedPlay != null) {
                if (requestedPlay && !remoteInPlayMode()) toggleRemotePlayback()
                else if (!requestedPlay && remoteInPlayMode()) toggleRemotePlayback()
            }
            onPlaybackChanged()
            onLocalPlaybackChanged()
            return
        }

        loadedUri = null
        loadedStationId = null
        clearOwnerTokens()
        remoteShouldPlay = false
        statusResolvedGeneration = attachmentGeneration
        statusFailedGeneration = null
        when (effectiveAuth) {
            LoadAuthSource.USER_SELECTED_RECEIVER, LoadAuthSource.EXPLICIT_USER_ACTION -> {
                mayLoadForSession = true
                initialLoadAllowedGeneration = attachmentGeneration
            }
            LoadAuthSource.CORRELATED_TRANSITION -> {
                mayLoadForSession = true
                recoveryLoadAllowedGeneration = attachmentGeneration
            }
            LoadAuthSource.NONE -> mayLoadForSession = false
        }
        if (requestedPlay == true) {
            failedUri = null
            mayLoadForSession = true
            initialLoadAllowedGeneration = attachmentGeneration
            explicitPlayRequestedGeneration = attachmentGeneration
            loadCurrentStation(forceReload = true, explicitAction = true)
            onPlaybackChanged()
            return
        }
        if (plannedForAttachment != null && recoveryLoadAllowedGeneration == attachmentGeneration) {
            loadCurrentStation()
            onPlaybackChanged()
            return
        }
        onLocalPlaybackChanged()
        onPlaybackChanged()
    }

    private fun adoptOwnedRemoteMedia(client: RemoteMediaClient, generation: Int) {
        if (!active || remoteClient !== client || generation != requestGeneration ||
            receiverLoadUri != null || pendingStop || unconfirmedStop ||
            receiverLoadAwaitingFormat != null || receiverPlayPending ||
            explicitStationSelection != null || explicitQueueNavigationPending ||
            !isCurrentActiveAttachment(client) || attachedSession === userEndedSession
        ) return
        val info = client.mediaInfo ?: return
        val custom = info.customData
        if (!PhoneCastPolicy.ownsRemoteMedia(custom?.optString(CUSTOM_OWNER))) return
        val rawUri = info.contentId?.takeIf { it.isNotBlank() } ?: return
        val stationId = custom?.optString(CUSTOM_STATION_ID)?.takeIf { it.isNotBlank() }
        val knownStation = stationId?.let(stationById)
            ?: stationId?.let { id -> currentStation()?.takeIf { it.channelId == id } }
        val uri = if (knownStation != null) {
            val approvedFeeds = buildSet {
                add(knownStation.streamUri)
                knownStation.availableFeeds().forEach { add(it.endpointUrl) }
            }
            rawUri.takeIf { it in approvedFeeds } ?: knownStation.streamUri
        } else {
            rawUri
        }
        if (loadedUri == uri && loadedStationId == stationId) return

        if (loadedUri != null) {
            // A new receiver identity is authoritative only after local transactions settle.
            if (freshPlannedMigration() != null || migrationPlaybackCommandInFlight ||
                migrationPlaybackTarget != null
            ) return
            when (client.mediaStatus?.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING,
                MediaStatus.PLAYER_STATE_PAUSED,
                MediaStatus.PLAYER_STATE_BUFFERING -> Unit
                else -> return
            }
            if (stationId == null) return
            cancelPlaybackCommand()
            cancelStopTimer?.invoke()
            cancelStopTimer = null
            requestGeneration += 1
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            explicitPlayRequestedGeneration = null
            confirmedMigrationAttachmentGeneration = null
        }
        loadedUri = uri
        loadedStationId = stationId
        val preservedToken = issuedOwnerToken
        if (preservedToken != null &&
            preservedToken.matchesSession(attachedSession) &&
            preservedToken.stationId == stationId
        ) {
            activeOwnerToken = preservedToken.token
        } else {
            clearOwnerTokens()
        }
        resetNowPlayingDelivery()
        failedUri = null
        mayLoadForSession = true
        remoteShouldPlay = remoteInPlayMode()
        correlatedTransition = null
        // Routing observes this identity in onPlaybackChanged and invalidates its poller key.
    }

    private fun relinquishForeignRemoteMedia(client: RemoteMediaClient): Boolean {
        if (receiverLoadUri != null || pendingStop || loadedUri == null) return false
        val info = client.mediaInfo ?: return false
        if (isOwnedRemoteMedia(client, info)) return false
        cancelPlaybackCommand()
        loadedUri = null
        loadedStationId = null
        clearOwnerTokens()
        resetNowPlayingDelivery()
        mayLoadForSession = false
        return true
    }

    private fun loadCurrentStation(forceReload: Boolean = false, explicitAction: Boolean = false) {
        val client = remoteClient ?: return
        if (relinquishForeignRemoteMedia(client)) {
            onPlaybackChanged()
            return
        }
        val currentInfo = client.mediaInfo
        val hasRemoteSession = try {
            client.hasMediaSession()
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Cast ownership unavailable", error)
            return
        }
        if ((hasRemoteSession || currentInfo != null) && !isOwnedRemoteMedia(client, currentInfo)) {
            PhoneDiagnosticLog.record(
                "Cast",
                "loadSkip reason=foreignSession hasSession=$hasRemoteSession hasInfo=${currentInfo != null}"
            )
            mayLoadForSession = false
            explicitStationSelection = null
            explicitQueueNavigationPending = false
            explicitQueueTarget = null
            initialLoadAllowedGeneration = null
            recoveryLoadAllowedGeneration = null
            onPlaybackChanged()
            return
        }
        val plannedForLoad = freshPlannedMigration()?.takeIf {
            plannedMigrationAttachmentGeneration == attachmentGeneration &&
                recoveryLoadAllowedGeneration == attachmentGeneration &&
                isCurrentActiveAttachment(client) && matchesPlannedTarget(attachedSession, it)
        }
        val hasExplicitPlayGrant = explicitPlayRequestedGeneration == attachmentGeneration
        val local = localController()
        val localItem = local?.currentMediaItem
        val station: RadioStation
        val uri: String
        var localMatchesStation = false
        if (plannedForLoad != null) {
            val resolvedStation = plannedForLoad.stationId?.let(stationById)
                ?: currentStation()?.takeIf { plannedForLoad.stationId == null || it.channelId == plannedForLoad.stationId }
                ?: run {
                    clearPlannedMigrationState()
                    return
                }
            station = resolvedStation
            uri = plannedForLoad.uri
        } else {
            val explicitTarget = explicitAction || hasExplicitPlayGrant
            station = currentStation()
                ?: (if (explicitTarget) fallbackStation() else null)
                ?: run {
                    PhoneDiagnosticLog.record("Cast", "loadSkip reason=noCurrentStation")
                    return
                }
            val itemStation = localItem?.mediaId?.let(RadioStation::parseChannelId)
            localMatchesStation = local != null && localItem != null && itemStation == station.channelId
            if (!localMatchesStation) {
                if (!explicitTarget) {
                    PhoneDiagnosticLog.record(
                        "Cast",
                        if (local == null || localItem == null) "loadSkip reason=noLocalItem hasLocal=${local != null}"
                        else "loadSkip reason=stationMismatch"
                    )
                    return
                }
                uri = station.streamUri
            } else {
                uri = resolvedItemUri(localItem, station.channelId) ?: station.streamUri
            }
        }
        if (failedUri == uri && !forceReload) return
        if (failedUri != null && failedUri != uri) failedUri = null

        val requestedChange = PhoneCastPolicy.shouldLoadCurrentStream(
            userSelectedReceiver = false,
            ownsRemoteMedia = loadedUri != null,
            remoteUri = loadedUri,
            requestedUri = uri,
            remoteStationId = loadedStationId,
            requestedStationId = station.channelId
        )
        val hasInitialPickerGrant = initialLoadAllowedGeneration == attachmentGeneration
        val isExplicitOrPickerLoad = forceReload || explicitAction || requestedChange ||
            hasInitialPickerGrant || hasExplicitPlayGrant
        val matchingTransition = freshCorrelatedTransition()?.takeIf {
            it.intentEpoch == intentEpoch && it.uri == uri &&
                (it.stationId == null || it.stationId == station.channelId)
        }
        val hasRecoveryGrant = recoveryLoadAllowedGeneration == attachmentGeneration &&
            (matchingTransition != null || plannedForLoad != null)
        if (!isExplicitOrPickerLoad && !hasRecoveryGrant) return
        val shouldLoad = forceReload || requestedChange ||
            (mayLoadForSession && loadedUri == null && (isExplicitOrPickerLoad || hasRecoveryGrant))
        if (!shouldLoad) return
        if (uri == receiverLoadUri && station.channelId == receiverLoadStationId) {
            receiverLoadIntentEpoch = intentEpoch
            return
        }

        val variantLabel = station.availableFeeds().firstOrNull { it.endpointUrl == uri }?.descriptor.orEmpty()
        syncObservedLocalTracks()
        val localTracksFresh = localMatchesStation && staleLocalTracks == null
        val selectedAudio = if (localTracksFresh) {
            selectedAudioFormat(local?.currentTracks)
        } else null
        val measuredCodec = if (selectedAudio == null && localMatchesStation &&
            (local?.playbackState == Player.STATE_READY || local?.playbackState == Player.STATE_BUFFERING)
        ) {
            com.impostorlabs.streamingradio.playback.LivePlaybackHub.snapshot()
                .takeIf { it.activeChannelId == station.channelId }
                ?.audioSpecs?.formatName
        } else null
        val contentType = PhoneCastPolicy.contentType(
            uri, variantLabel, measuredCodec = measuredCodec,
            sampleMimeType = selectedAudio?.sampleMimeType,
            containerMimeType = selectedAudio?.containerMimeType
        )
        val ambiguousLiveFlac = contentType == "audio/flac" && selectedAudio == null &&
            !uri.substringBefore('?').lowercase(java.util.Locale.ROOT).endsWith(".flac")
        if ((contentType == null || ambiguousLiveFlac) && selectedAudio == null && local != null) {
            val canProbeExistingLocal = localMatchesStation && localItem != null &&
                local.playerError == null && local.playbackState != Player.STATE_ENDED
            if (canProbeExistingLocal) {
                if (receiverLoadUri != null) {
                    receiverLoadLease?.close()
                    receiverLoadLease = null
                    receiverLoadUri = null
                    receiverLoadStationId = null
                    cancelPlaybackCommand()
                    cancelStopTimer?.invoke()
                    cancelStopTimer = null
                    requestGeneration += 1
                }
                if (local.playbackState == Player.STATE_IDLE) local.prepare()
                receiverLoadAwaitingFormat = PlaybackTarget(
                    localItem!!.mediaId,
                    resolvedItemUri(localItem, station.channelId)
                )
                PhoneDiagnosticLog.record(
                    "Cast",
                    "loadWaitFormat state=${local.playbackState} codec=$measuredCodec"
                )
                onPlaybackChanged()
                return
            } else if (explicitAction || hasExplicitPlayGrant) {
                markCurrentLocalTracksStale()
                val probedMediaId = prepareLocalForFormatProbe(station)
                if (!probedMediaId.isNullOrBlank()) {
                    if (receiverLoadUri != null) {
                        receiverLoadLease?.close()
                        receiverLoadLease = null
                        receiverLoadUri = null
                        receiverLoadStationId = null
                        cancelPlaybackCommand()
                        cancelStopTimer?.invoke()
                        cancelStopTimer = null
                        requestGeneration += 1
                    }
                    receiverLoadAwaitingFormat = PlaybackTarget(probedMediaId, uri)
                    PhoneDiagnosticLog.record("Cast", "loadWaitFormat silentProbe=true")
                    onPlaybackChanged()
                    return
                }
            }
        }
        receiverLoadAwaitingFormat = null
        if (contentType == null) {
            PhoneDiagnosticLog.record("Cast", "loadSkip reason=unknownMime")
            if (loadedUri != null) {
                receiverLoadLease?.close()
                val lease = handoffLease()
                receiverLoadLease = lease
                receiverLoadUri = uri
                receiverLoadStationId = station.channelId
                stopOldRemoteThenResumeLocal(client, uri, station.channelId, lease)
            }
            return
        }

        if (hasInitialPickerGrant) initialLoadAllowedGeneration = null
        if (recoveryLoadAllowedGeneration == attachmentGeneration) recoveryLoadAllowedGeneration = null
        val explicitPlay = explicitPlayRequestedGeneration == attachmentGeneration
        if (explicitPlay) explicitPlayRequestedGeneration = null
        receiverLoadIntentEpoch = intentEpoch
        val previousLocalPlaying = localController()?.playWhenReady == true
        val initialLoad = loadedUri == null
        val transferWantsPlay = plannedForLoad?.shouldPlay ?: (matchingTransition?.shouldPlay == true)
        val autoplay = when {
            plannedForLoad != null -> plannedForLoad.shouldPlay
            initialLoad -> previousLocalPlaying || transferWantsPlay || explicitPlay
            else -> remoteShouldPlay
        }
        val shouldPlayAfterLoad: (Boolean) -> Boolean = { phoneWantsPlay ->
            if (intentEpoch != receiverLoadIntentEpoch) false
            else if (plannedForLoad != null) plannedForLoad.shouldPlay && remoteShouldPlay
            else if (initialLoad && phoneWantsPlay != previousLocalPlaying) phoneWantsPlay
            else remoteShouldPlay && (!initialLoad || phoneWantsPlay || transferWantsPlay || explicitPlay)
        }
        remoteShouldPlay = autoplay
        cancelPlaybackCommand()
        cancelStopTimer?.invoke()
        cancelStopTimer = null
        val token = ++requestGeneration
        val loadMigrationOpId = plannedForLoad?.opId
        receiverPlayPending = false
        pendingStop = false
        unconfirmedStop = false
        receiverLoadUri = uri
        receiverLoadStationId = station.channelId
        receiverLoadMigrationOpId = loadMigrationOpId
        resetNowPlayingDelivery()
        val snap = nowPlayingSnapshot()?.takeIf { it.stationId == station.channelId }
        val artUrl = if (isOnlineArtworkEnabled() && snap?.artworkExplicitlyCleared != true) {
            listOfNotNull(snap?.artworkUrl, station.artworkLink).firstOrNull(::isSafeHttpsUrl)
        } else null
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, snap?.title?.takeIf { it.isNotBlank() } ?: station.title)
            val artist = snap?.artist?.takeIf { it.isNotBlank() } ?: station.category.takeIf { it.isNotBlank() }
            if (artist != null) putString(MediaMetadata.KEY_ARTIST, artist)
            putString(MediaMetadata.KEY_SUBTITLE, station.title)
            snap?.subtitle?.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_ALBUM_TITLE, it) }
            if (artUrl != null) runCatching { addImage(WebImage(Uri.parse(artUrl))) }
        }
        val fallbackUrls = JSONArray().apply {
            station.availableFeeds()
                .filter { variant ->
                    variant.endpointUrl != uri && isSafeHttpsUrl(variant.endpointUrl) &&
                        PhoneCastPolicy.contentType(variant.endpointUrl, variant.descriptor) == contentType
                }
                .map { it.endpointUrl }.distinct().forEach { put(it) }
        }
        val candidateOwnerToken = java.util.UUID.randomUUID().toString()
        val loadSession = attachedSession
        val customData = JSONObject()
            .put(CUSTOM_OWNER, PhoneCastPolicy.OWNER_MARKER)
            .put(CUSTOM_OWNER_TOKEN, candidateOwnerToken)
            .put(CUSTOM_STATION_ID, station.channelId)
            .put(CUSTOM_STATION_NAME, station.title)
        val quality = snap?.streamQuality?.takeIf { it.isNotBlank() }
            ?: PhoneCastMetadataPoller.formatQuality(
                PhoneCastMetadataPoller.codecFromContentType(contentType),
                station.availableFeeds().firstOrNull { it.endpointUrl == uri }?.bitrateKbps ?: 0
            )
        if (!quality.isNullOrBlank()) customData.put(CUSTOM_STREAM_QUALITY, quality)
        if (fallbackUrls.length() > 0) customData.put(CUSTOM_FALLBACK_URLS, fallbackUrls)
        val mediaInfo = MediaInfo.Builder(uri)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType(contentType)
            .setMetadata(metadata)
            .setCustomData(customData)
            .build()

        receiverLoadLease?.close()
        val lease = handoffLease()
        receiverLoadLease = lease
        val request = MediaLoadRequestData.Builder().setMediaInfo(mediaInfo).setAutoplay(false).build()
        PhoneDiagnosticLog.record("Cast", "loadStart mime=$contentType autoplay=$autoplay")
        val pending = try {
            client.load(request)
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Cast load request failed", error)
            PhoneDiagnosticLog.record("Cast", "loadThrow")
            handleLoadFailure(client, uri, station.channelId, lease)
            onPlaybackChanged()
            return
        }
        onPlaybackChanged()
        pending.setResultCallback { result ->
            if (token != requestGeneration || receiverLoadUri != uri || receiverLoadStationId != station.channelId) {
                lease?.close()
                return@setResultCallback
            }
            if (loadMigrationOpId != null) {
                val livePlanned = freshPlannedMigration()
                if (livePlanned == null || livePlanned.opId != loadMigrationOpId ||
                    plannedMigrationAttachmentGeneration != attachmentGeneration
                ) {
                    receiverLoadUri = null
                    receiverLoadStationId = null
                    receiverLoadMigrationOpId = null
                    receiverPlayPending = false
                    lease?.close()
                    if (receiverLoadLease === lease) receiverLoadLease = null
                    onPlaybackChanged()
                    return@setResultCallback
                }
            }
            if (!active) {
                receiverLoadUri = null
                receiverLoadStationId = null
                receiverLoadMigrationOpId = null
                correlatedTransition = null
                if (result.status.isSuccess) {
                    commitOwnerToken(loadSession, station.channelId, candidateOwnerToken)
                    if (lease != null) lease.confirm(uri, station.channelId) { phoneWantsPlay ->
                        val shouldPlay = shouldPlayAfterLoad(phoneWantsPlay)
                        if (shouldPlay && token == requestGeneration && remoteClient === client &&
                            intentEpoch == receiverLoadIntentEpoch
                        ) {
                            remoteShouldPlay = true
                            issuePlaybackCommand(
                                client, attachmentGeneration, wantPlay = true,
                                localPauseConfirmedByLease = true
                            )
                        }
                    }
                    else if (autoplay) client.pause()
                } else if (loadedUri != null) {
                    stopOldRemoteThenResumeLocal(client, uri, station.channelId, lease)
                } else lease?.close()
                return@setResultCallback
            }
            receiverLoadUri = null
            receiverLoadStationId = null
            receiverLoadMigrationOpId = null
            correlatedTransition = null
            if (result.status.isSuccess) {
                lease?.close()
                loadedUri = uri
                loadedStationId = station.channelId
                failedUri = null
                var loadCommitted = true
                val confirmingMigration = plannedForLoad != null &&
                    plannedMigrationAttachmentGeneration == attachmentGeneration
                val current = localController()
                val currentStationId = current?.currentMediaItem?.mediaId?.let(RadioStation::parseChannelId)
                val currentUri = resolvedItemUri(current?.currentMediaItem, currentStationId)
                PhoneDiagnosticLog.record(
                    "Cast",
                    "loadResult ok=true matchLocal=${current != null && currentStationId == station.channelId && PhoneCastPolicy.shouldPauseLocalAfterLoad(true, currentUri, uri)}"
                )
                if (current != null && currentStationId == station.channelId && currentStation()?.channelId == station.channelId &&
                    PhoneCastPolicy.shouldPauseLocalAfterLoad(true, currentUri, uri)
                ) {
                    val shouldPlay = shouldPlayAfterLoad(current.playWhenReady)
                    remoteShouldPlay = shouldPlay
                    val localPaused = pauseLocalBeforeRemotePlay(localPauseConfirmedByLease = false)
                    if (token != requestGeneration || remoteClient !== client ||
                        intentEpoch != receiverLoadIntentEpoch
                    ) return@setResultCallback
                    if (!localPaused) {
                        loadCommitted = false
                        loadedUri = null
                        loadedStationId = null
                        failedUri = uri
                        remoteShouldPlay = false
                        if (confirmingMigration) revokePlannedMigration(recordTombstone = false)
                    } else if (shouldPlay) {
                        receiverPlayPending = true
                        if (confirmingMigration) {
                            issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = true)
                        } else {
                            issuePlaybackCommand(client, attachmentGeneration, wantPlay = true)
                        }
                    } else if (confirmingMigration) {
                        migrationPlaybackTarget = false
                        migrationPlaybackCommandInFlight = false
                        reconcileMigrationPlayback(client)
                    }
                } else if (confirmingMigration) {
                    val shouldPlay = shouldPlayAfterLoad(false)
                    remoteShouldPlay = shouldPlay
                    if (shouldPlay) {
                        receiverPlayPending = true
                        issueMigrationPlaybackCommand(client, attachmentGeneration, wantPlay = true)
                    } else {
                        migrationPlaybackTarget = false
                        migrationPlaybackCommandInFlight = false
                        reconcileMigrationPlayback(client)
                    }
                } else if (explicitPlay && (current == null || currentStationId == null)) {
                    val shouldPlay = shouldPlayAfterLoad(false)
                    remoteShouldPlay = shouldPlay
                    val localPaused = pauseLocalBeforeRemotePlay(localPauseConfirmedByLease = false)
                    if (token != requestGeneration || remoteClient !== client ||
                        intentEpoch != receiverLoadIntentEpoch
                    ) return@setResultCallback
                    if (!localPaused) {
                        loadCommitted = false
                        loadedUri = null
                        loadedStationId = null
                        failedUri = uri
                        remoteShouldPlay = false
                    } else if (shouldPlay) {
                        receiverPlayPending = true
                        issuePlaybackCommand(client, attachmentGeneration, wantPlay = true)
                    }
                } else if (current != null && currentStationId != null && currentStationId != station.channelId) {
                    commitOwnerToken(loadSession, station.channelId, candidateOwnerToken)
                    loadCurrentStation()
                    loadCommitted = false
                }
                if (loadCommitted) {
                    commitOwnerToken(loadSession, station.channelId, candidateOwnerToken)
                }
            } else {
                PhoneDiagnosticLog.record("Cast", "loadResult ok=false code=${result.status.statusCode}")
                handleLoadFailure(client, uri, station.channelId, lease)
            }
            onPlaybackChanged()
        }
    }

    private fun confirmPlannedMigrationComplete() {
        confirmedMigrationAttachmentGeneration = attachmentGeneration
        plannedMigration = null
        plannedMigrationAttachmentGeneration = null
        migrationPlaybackTarget = null
        migrationPlaybackCommandInFlight = false
        if (correlatedTransition?.fromPlannedMigration == true) correlatedTransition = null
    }

    private fun issueMigrationPlaybackCommand(client: RemoteMediaClient, generation: Int, wantPlay: Boolean) {
        issuePlaybackCommand(client, generation, wantPlay, migration = true)
    }

    /** All receiver PLAY commands pass this gate, regardless of station identity. */
    private fun pauseLocalBeforeRemotePlay(localPauseConfirmedByLease: Boolean): Boolean {
        if (!active) return localPauseConfirmedByLease
        return try {
            val local = localController() ?: return false
            if (local.playWhenReady || local.isPlaying) local.pause()
            !local.playWhenReady && !local.isPlaying
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Could not confirm local pause", error)
            false
        }
    }

    private fun cancelPlaybackCommand() {
        cancelPlaybackTimer?.invoke()
        cancelPlaybackTimer = null
        playbackCommand = null
        receiverPlayPending = false
        migrationPlaybackCommandInFlight = false
    }

    private fun isCurrentPlaybackCommand(command: PlaybackCommand): Boolean =
        playbackCommand === command && remoteClient === command.client &&
            attachmentGeneration == command.attachmentGeneration &&
            requestGeneration == command.requestGeneration && intentEpoch == command.intentEpoch &&
            attachedSession !== userEndedSession &&
            (command.migrationOpId == null || plannedMigration?.opId == command.migrationOpId)

    private fun issuePlaybackCommand(
        client: RemoteMediaClient,
        generation: Int,
        wantPlay: Boolean,
        migration: Boolean = false,
        localPauseConfirmedByLease: Boolean = false
    ) {
        if (remoteClient !== client || generation != attachmentGeneration) return
        val migrationOpId = if (migration) freshPlannedMigration()?.opId ?: return else null
        cancelPlaybackCommand()
        val command = PlaybackCommand(
            client, generation, requestGeneration, intentEpoch, wantPlay, migrationOpId
        )
        playbackCommand = command
        if (migration) migrationPlaybackTarget = wantPlay
        if (wantPlay && !pauseLocalBeforeRemotePlay(localPauseConfirmedByLease)) {
            finishPlaybackCommand(command, success = false)
            return
        }
        // Pausing the local controller can synchronously dispatch a newer user intent.
        if (!isCurrentPlaybackCommand(command)) return
        remoteShouldPlay = wantPlay
        receiverPlayPending = wantPlay
        migrationPlaybackCommandInFlight = migration
        try {
            cancelPlaybackTimer = scheduleDelayed(PLAYBACK_COMMAND_TIMEOUT_MS) {
                if (isCurrentPlaybackCommand(command)) {
                    finishPlaybackCommand(command, success = false)
                }
            }
            if (!isCurrentPlaybackCommand(command)) return
            @Suppress("UNCHECKED_CAST", "USELESS_CAST")
            val pending = (if (wantPlay) client.play() else client.pause()) as Any? as
                com.google.android.gms.common.api.PendingResult<RemoteMediaClient.MediaChannelResult>?
            if (!isCurrentPlaybackCommand(command)) return
            if (pending != null) {
                pending.setResultCallback { result ->
                    if (!isCurrentPlaybackCommand(command)) return@setResultCallback
                    if (!result.status.isSuccess) {
                        PhoneDiagnosticLog.record(
                            "Cast",
                            "playCmdResult wantPlay=${command.wantPlay} ok=false code=${result.status.statusCode} migration=${command.migrationOpId != null}"
                        )
                        if (command.wantPlay && command.migrationOpId == null) {
                            // Live-edge resume on our receiver may supersede PLAY with a fresh reload.
                            command.allowObservedSuccess = true
                            observePlaybackCommand()
                        } else {
                            finishPlaybackCommand(command, success = false)
                        }
                    } else {
                        command.resultSucceeded = true
                        observePlaybackCommand()
                    }
                }
            } else {
                // Test doubles may complete synchronously without a PendingResult.
                // Without observed playback, the same watchdog still bounds the wait.
                command.resultSucceeded = true
            }
            observePlaybackCommand()
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastController", "Cast playback command failed", error)
            if (isCurrentPlaybackCommand(command)) finishPlaybackCommand(command, success = false)
        }
    }

    private fun observePlaybackCommand() {
        val command = playbackCommand ?: return
        if (!isCurrentPlaybackCommand(command)) return
        if (command.migrationOpId != null && freshPlannedMigration()?.opId != command.migrationOpId) return
        val state = command.client.mediaStatus?.playerState
        if (command.wantPlay && state == MediaStatus.PLAYER_STATE_PLAYING) receiverPlayPending = false
        val reachedTarget = if (command.wantPlay) {
            state == MediaStatus.PLAYER_STATE_PLAYING
        } else {
            state == MediaStatus.PLAYER_STATE_PAUSED || state == MediaStatus.PLAYER_STATE_IDLE
        }
        if ((command.resultSucceeded || command.allowObservedSuccess) && reachedTarget) {
            finishPlaybackCommand(command, success = true)
        }
    }

    private fun finishPlaybackCommand(command: PlaybackCommand, success: Boolean) {
        if (!isCurrentPlaybackCommand(command)) return
        cancelPlaybackCommand()
        remoteShouldPlay = remoteInPlayMode()
        if (success) {
            failedUri = null
            if (command.migrationOpId != null) reconcileMigrationPlayback(command.client)
        } else {
            if (command.migrationOpId != null) revokePlannedMigration(recordTombstone = false)
            if (!remoteShouldPlay) {
                failedUri = loadedUri
                onMessage("Could not confirm Cast playback. Tap Play to retry.")
            }
            // An uncertain PLAY may still execute remotely. Never resume the phone here.
            runCatching { command.client.requestStatus() }
        }
        if (active) onPlaybackChanged()
    }

    private fun reconcileMigrationPlayback(client: RemoteMediaClient) {
        val expectedPlay = migrationPlaybackTarget ?: return
        if (plannedMigrationAttachmentGeneration != attachmentGeneration || loadedUri == null) return
        if (freshPlannedMigration() == null) return
        if (migrationPlaybackCommandInFlight) return
        val observedState = client.mediaStatus?.playerState
        val observedPlaying = observedState == MediaStatus.PLAYER_STATE_PLAYING ||
            observedState == MediaStatus.PLAYER_STATE_BUFFERING
        if (expectedPlay == observedPlaying) {
            if (expectedPlay) receiverPlayPending = false
            remoteShouldPlay = expectedPlay
            confirmPlannedMigrationComplete()
        }
    }

    private fun handleLoadFailure(
        client: RemoteMediaClient,
        uri: String,
        stationId: String,
        lease: PhoneCastHandoffLease?
    ) {
        receiverPlayPending = false
        receiverLoadUri = null
        receiverLoadStationId = null
        correlatedTransition = null
        clearPlannedMigrationState()
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        failedUri = uri
        onMessage("Could not start this station on the Cast device.")
        if (loadedUri != null) stopOldRemoteThenResumeLocal(client, uri, stationId, lease)
        else lease?.close()
    }

    private fun stopOldRemoteThenResumeLocal(
        client: RemoteMediaClient,
        requestedUri: String,
        stationId: String,
        lease: PhoneCastHandoffLease? = null
    ) {
        cancelPlaybackCommand()
        cancelStopTimer?.invoke()
        pendingStop = true
        resetNowPlayingDelivery()
        val stopToken = ++requestGeneration
        val stopAttachment = attachmentGeneration
        val stopIntent = intentEpoch
        cancelStopTimer = scheduleDelayed(PLAYBACK_COMMAND_TIMEOUT_MS) {
            if (stopToken == requestGeneration && attachmentGeneration == stopAttachment &&
                remoteClient === client && pendingStop
            ) {
                cancelStopTimer = null
                pendingStop = false
                receiverLoadUri = null
                receiverLoadStationId = null
                lease?.close()
                reconcileFailedStop(client)
                if (active) onPlaybackChanged()
            }
        }
        onPlaybackChanged()
        runCatching {
            client.stop().setResultCallback { result ->
                if (stopToken != requestGeneration || attachmentGeneration != stopAttachment ||
                    remoteClient !== client || !pendingStop
                ) {
                    lease?.close()
                    return@setResultCallback
                }
                cancelStopTimer?.invoke()
                cancelStopTimer = null
                val resumePhone = remoteShouldPlay && stopIntent == intentEpoch
                receiverLoadUri = null
                receiverLoadStationId = null
                pendingStop = false
                if (result.status.isSuccess) {
                    loadedUri = null
                    loadedStationId = null
                    clearOwnerTokens()
                    remoteShouldPlay = false
                    if (!active) {
                        if (resumePhone) lease?.resume(requestedUri, stationId) else lease?.close()
                        return@setResultCallback
                    }
                    lease?.close()
                    val current = localController()
                    val currentItem = current?.currentMediaItem
                    val currentStationId = currentItem?.mediaId?.let(RadioStation::parseChannelId)
                    val currentUri = resolvedItemUri(currentItem, currentStationId)
                    if (resumePhone && current != null && currentStationId == stationId &&
                        currentStation()?.channelId == stationId && currentUri == requestedUri && !current.playWhenReady
                    ) current.play()
                } else {
                    lease?.close()
                    reconcileFailedStop(client)
                }
                if (active) onPlaybackChanged()
            }
        }.onFailure {
            if (stopToken != requestGeneration || attachmentGeneration != stopAttachment ||
                remoteClient !== client || !pendingStop
            ) {
                lease?.close()
                return@onFailure
            }
            cancelStopTimer?.invoke()
            cancelStopTimer = null
            receiverLoadUri = null
            receiverLoadStationId = null
            pendingStop = false
            lease?.close()
            reconcileFailedStop(client)
            if (active) onPlaybackChanged()
        }
    }

    private fun reconcileFailedStop(client: RemoteMediaClient) {
        if (!active || remoteClient !== client) return
        unconfirmedStop = true
        onMessage("Could not confirm Cast stopped. Phone playback wasn't resumed.")
        runCatching { client.requestStatus() }.onFailure { error ->
            android.util.Log.w("PhoneCastController", "Could not refresh receiver status after failed stop", error)
        }
    }

    private fun clearRemote() {
        cancelStatusAttempt()
        receiverPlayPending = false
        pendingStop = false
        receiverLoadAwaitingFormat = null
        staleLocalTracks = null
        unconfirmedStop = false
        receiverLoadLease?.close()
        receiverLoadLease = null
        attachedSession?.let { old -> runCatching { old.removeCastListener(castListener) } }
        attachedSession = null
        attachedDeviceId = null
        remoteClient?.let { client -> remoteCallback?.let(client::unregisterCallback) }
        remoteClient = null
        remoteCallback = null
        receiverLoadUri = null
        receiverLoadStationId = null
        receiverLoadMigrationOpId = null
        cancelPlaybackCommand()
        cancelStopTimer?.invoke()
        cancelStopTimer = null
        requestGeneration += 1
        attachmentGeneration += 1
        loadedUri = null
        loadedStationId = null
        clearOwnerTokens()
        resetNowPlayingDelivery()
        failedUri = null
        statusResolvedGeneration = null
        statusFailedGeneration = null
        passiveResumeAttachment = false
        initialLoadAllowedGeneration = null
        recoveryLoadAllowedGeneration = null
        explicitPlayRequestedGeneration = null
        explicitStationSelection = null
        explicitQueueNavigationPending = false
        explicitQueueTarget = null
        onPlaybackChanged()
        mayLoadForSession = false
    }

    private fun endSession(session: CastSession) {
        recordEndedSession(session)
        clearRevokedMigrationSession(session)
        if (attachedSession != null && session !== attachedSession) {
            onPlaybackChanged()
            return
        }
        if (session === userEndedSession) {
            userEndedSession = null
            correlatedTransition = null
            clearRemote()
            return
        }
        if (loadedUri != null && freshCorrelatedTransition() == null) {
            captureCorrelatedTransition(allowResumeInitialLoad = false)
        }
        clearRemote()
    }

    private fun markUnavailable() {
        unavailable = true
        castButton?.get()?.apply {
            isEnabled = false
            contentDescription = "Cast unavailable: Google Play services required"
            tooltipText = contentDescription
        }
    }

    internal companion object {
        const val CUSTOM_OWNER = "app"
        const val CUSTOM_OWNER_TOKEN = "ownerToken"
        const val CUSTOM_STATION_ID = "stationId"
        const val CUSTOM_STATION_NAME = "stationName"
        const val CUSTOM_STREAM_QUALITY = "streamQuality"
        const val CUSTOM_FALLBACK_URLS = "fallbackUrls"
        const val NOW_PLAYING_NAMESPACE = "urn:x-cast:com.impostorlabs.streamingradio.nowplaying"
        const val TRANSFER_TTL_MS = 30_000L
        const val MIGRATION_TTL_MS = 15_000L
        const val REVOKED_MIGRATION_GRACE_MS = 15_000L
        const val STATUS_RETRY_DELAY_MS = 1_000L
        const val STATUS_WATCHDOG_MS = 2_500L
        const val STATUS_REQUEST_TIMEOUT_MS = 5_000L
        const val MAX_STATUS_RETRIES = 2
        const val PLAYBACK_COMMAND_TIMEOUT_MS = 12_000L
        const val METADATA_SEND_TIMEOUT_MS = 5_000L
        private const val MAX_ENDED_SESSION_HISTORY = 16

        private fun normalizeReceiverAliases(aliases: Iterable<String>): Set<String> {
            val normalized = linkedSetOf<String>()
            for (rawAlias in aliases) {
                val alias = rawAlias.trim()
                if (alias.isNotEmpty()) normalized.add(alias)
            }
            return normalized
        }

        private fun isSafeHttpsUrl(url: String?): Boolean =
            !url.isNullOrBlank() && url.trim().startsWith("https://", ignoreCase = true)

        private fun defaultDelayedScheduler(): (Long, () -> Unit) -> () -> Unit = { delayMs, task ->
            val handler = Handler(Looper.getMainLooper())
            val runnable = Runnable { task() }
            handler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { handler.removeCallbacks(runnable) }
            cancel
        }
    }
}
