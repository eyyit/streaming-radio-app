package com.impostorlabs.streamingradio.phone

import androidx.media3.common.Player

/**
 * Tracks Cast speaker requests independently of phone screens.
 * Membership changes are confirmed within bounded waits; bulk additions run in order.
 * Migration verifies the receiver before restoring survivors, and local handoff
 * waits for Cast termination before starting playback.
 */
internal class PhoneCastSpeakerCoordinator(
    private val gateway: Gateway,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val scheduleDelayed: (Long, () -> Unit) -> () -> Unit
) {
    data class TargetItem(
        val routeId: String,
        val name: String,
        val aliases: Set<String> = emptySet()
    )

    data class EnvironmentSnapshot(
        val owned: Boolean,
        val sessionToken: Int,
        val deviceId: String?,
        val isRemotePlaying: Boolean,
        val controllerId: String?,
        val activeSpeakers: List<PhoneCastSpeakerState.ActiveSpeaker>,
        val addableSpeakers: List<PhoneCastSpeakerState.AvailableSpeaker>,
        val isMigrationTargetSession: Boolean,
        val isIndividualMembershipKnown: Boolean = false,
        val rawCastSessionToken: Int = if (owned) sessionToken else 0,
        val endedCastSessionTokens: Set<Int> = emptySet(),
        val plannedMigrationActive: Boolean = true
    )

    enum class MigrationPhase {
        REQUESTING_TRANSFER,
        VERIFYING_DESTINATION,
        READDING_SURVIVORS
    }

    enum class LocalHandoffPhase {
        ENDING_CAST,
        STARTING_LOCAL
    }

    sealed class OpState {
        object Idle : OpState()

        data class Adding(
            val routeId: String,
            val name: String,
            val sessionToken: Int,
            val controllerId: String,
            val deadlineMs: Long
        ) : OpState()

        data class Removing(
            val routeId: String,
            val name: String,
            val sessionToken: Int,
            val controllerId: String,
            val deadlineMs: Long
        ) : OpState()

        data class Switching(
            val routeId: String,
            val name: String,
            val sourceSessionToken: Int,
            val targetAliases: Set<String>,
            val expectedPlaying: Boolean,
            val deadlineMs: Long
        ) : OpState()

        data class Migrating(
            val removedRouteId: String,
            val removedName: String,
            val sourceSessionToken: Int,
            val targetRouteId: String,
            val targetName: String,
            val targetAliases: Set<String>,
            val expectedPlaying: Boolean,
            val phase: MigrationPhase,
            val remainingSurvivors: List<TargetItem>,
            val totalSurvivors: Int,
            val reconnectedSurvivors: Int,
            val inFlightSurvivor: TargetItem?,
            val deadlineMs: Long
        ) : OpState()

        data class BulkAdding(
            val sessionToken: Int,
            val remainingQueue: List<TargetItem>,
            val completedCount: Int,
            val totalCount: Int,
            val inFlight: TargetItem?,
            val cancelledRemaining: Boolean,
            val deadlineMs: Long
        ) : OpState()

        data class LocalHandoff(
            val sourceSessionToken: Int,
            val targetStationId: String,
            val targetStationName: String,
            val phase: LocalHandoffPhase,
            val deadlineMs: Long
        ) : OpState()
    }

    data class StatusNotice(
        val message: String,
        val isError: Boolean,
        val expiresAtMs: Long
    )

    interface Gateway {
        fun readSnapshot(): EnvironmentSnapshot
        fun selectMr2Route(controllerId: String, routeId: String): Boolean
        fun deselectMr2Route(controllerId: String, routeId: String): Boolean
        fun preparePlannedMigration(targetAliases: Set<String>, targetName: String, deadlineMs: Long): Boolean
        fun cancelPlannedMigration()
        fun selectAxRoute(routeId: String): Boolean
        fun endCastForLocalHandoff(): Boolean
        fun startLocalPlayback(stationId: String): Boolean
        fun setActiveDiscoveryEnabled(enabled: Boolean)
        fun onStateChanged()
        fun onUserNotice(message: String, isError: Boolean)
    }

    var state: OpState = OpState.Idle
        private set

    var notice: StatusNotice? = null
        private set

    private var cancelSpeakerOperationTimeout: (() -> Unit)? = null
    private var cancelStatusNoticeExpiry: (() -> Unit)? = null
    private var speakerOperationGeneration = 0

    fun activeNotice(): StatusNotice? {
        val activeStatusNotice = notice ?: return null
        if (clockMs() >= activeStatusNotice.expiresAtMs) {
            notice = null
            return null
        }
        return activeStatusNotice
    }

    fun isRouteAdding(routeId: String): Boolean = when (val addOperation = state) {
        is OpState.Adding -> sameRoute(addOperation.routeId, routeId)
        is OpState.BulkAdding -> addOperation.inFlight?.let { sameRoute(it.routeId, routeId) } == true
        else -> false
    }

    fun isRouteRemoving(routeId: String): Boolean = when (val removeOperation = state) {
        is OpState.Removing -> sameRoute(removeOperation.routeId, routeId)
        else -> false
    }

    fun isRouteMigrating(routeId: String): Boolean = when (val migrationOperation = state) {
        is OpState.Migrating -> sameRoute(migrationOperation.removedRouteId, routeId)
        else -> false
    }

    fun isRouteSwitching(routeId: String): Boolean = when (val switchOperation = state) {
        is OpState.Switching -> sameRoute(switchOperation.routeId, routeId)
        else -> false
    }

    fun isBusy(): Boolean = state !is OpState.Idle

    fun requestAddSpeaker(routeId: String, name: String): Boolean {
        if (state !is OpState.Idle) return false
        val addSnapshot = gateway.readSnapshot()
        val addControllerId = addSnapshot.controllerId
        if (!addSnapshot.owned || addControllerId == null) return false
        if (addSnapshot.addableSpeakers.none { sameRoute(it.id, routeId) }) return false
        clearNotice()
        if (!gateway.selectMr2Route(addControllerId, routeId)) {
            postNotice("Couldn't add $name", isError = true)
            return false
        }
        val addConfirmationExpiresAtMs = clockMs() + MEMBER_OP_TIMEOUT_MS
        setState(
            OpState.Adding(routeId, name, addSnapshot.sessionToken, addControllerId, addConfirmationExpiresAtMs),
            MEMBER_OP_TIMEOUT_MS
        )
        return true
    }

    fun requestRemoveSpeaker(routeId: String, name: String): Boolean {
        if (state !is OpState.Idle) return false
        val removeSnapshot = gateway.readSnapshot()
        val removeControllerId = removeSnapshot.controllerId
        if (!removeSnapshot.owned || removeControllerId == null) return false
        val speakerToRemove = removeSnapshot.activeSpeakers.firstOrNull { sameRoute(it.id, routeId) } ?: return false
        if (!speakerToRemove.canDeselect) return false
        clearNotice()
        if (!gateway.deselectMr2Route(removeControllerId, routeId)) {
            postNotice("Couldn't remove $name", isError = true)
            return false
        }
        val removeConfirmationExpiresAtMs = clockMs() + MEMBER_OP_TIMEOUT_MS
        setState(
            OpState.Removing(routeId, name, removeSnapshot.sessionToken, removeControllerId, removeConfirmationExpiresAtMs),
            MEMBER_OP_TIMEOUT_MS
        )
        return true
    }

    fun requestBulkAdd(targets: List<TargetItem>): Boolean {
        if (state !is OpState.Idle || targets.isEmpty()) return false
        val bulkAddSnapshot = gateway.readSnapshot()
        if (!bulkAddSnapshot.owned || bulkAddSnapshot.controllerId == null) return false
        val eligibleAddTargets = targets.filter { target ->
            bulkAddSnapshot.addableSpeakers.any { sameRoute(it.id, target.routeId) }
        }
        if (eligibleAddTargets.isEmpty()) return false
        clearNotice()
        val bulkAddProgress = OpState.BulkAdding(
            sessionToken = bulkAddSnapshot.sessionToken,
            remainingQueue = eligibleAddTargets,
            completedCount = 0,
            totalCount = eligibleAddTargets.size,
            inFlight = null,
            cancelledRemaining = false,
            deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
        )
        state = bulkAddProgress
        gateway.setActiveDiscoveryEnabled(true)
        advanceBulkAdd(bulkAddProgress, bulkAddSnapshot)
        return true
    }

    /** Drops queued additions while retaining confirmation of the request already sent. */
    fun cancelBulkAddRemaining() {
        val bulkAddOperation = state as? OpState.BulkAdding ?: return
        if (bulkAddOperation.cancelledRemaining) return
        val cancelledBulkAddProgress = bulkAddOperation.copy(remainingQueue = emptyList(), cancelledRemaining = true)
        if (cancelledBulkAddProgress.inFlight == null) {
            finishOp(
                message = "Added ${cancelledBulkAddProgress.completedCount} of ${cancelledBulkAddProgress.totalCount} speakers",
                isError = cancelledBulkAddProgress.completedCount < cancelledBulkAddProgress.totalCount
            )
            return
        }
        state = cancelledBulkAddProgress
        gateway.onStateChanged()
    }

    fun requestSwitchDestination(routeId: String, name: String, targetAliases: Set<String>): Boolean {
        if (state is OpState.Migrating || state is OpState.Switching) return false
        if (state !is OpState.Idle) interruptForSupersedingAction()
        val switchSnapshot = gateway.readSnapshot()
        if (!switchSnapshot.owned) return false
        clearNotice()
        val switchTargetAliases = PhoneCastSpeakerState.normalizedAliases(routeId, targetAliases)
        if (!gateway.preparePlannedMigration(switchTargetAliases, name, TRANSFER_TIMEOUT_MS)) {
            postNotice("Couldn't switch playback to $name", isError = true)
            return false
        }
        if (!gateway.selectAxRoute(routeId)) {
            gateway.cancelPlannedMigration()
            postNotice("Couldn't switch playback to $name", isError = true)
            return false
        }
        val switchConfirmationExpiresAtMs = clockMs() + TRANSFER_TIMEOUT_MS
        setState(
            OpState.Switching(
                routeId = routeId,
                name = name,
                sourceSessionToken = switchSnapshot.sessionToken,
                targetAliases = switchTargetAliases,
                expectedPlaying = switchSnapshot.isRemotePlaying,
                deadlineMs = switchConfirmationExpiresAtMs
            ),
            TRANSFER_TIMEOUT_MS
        )
        return true
    }

    fun requestMigrateOffSpeaker(speaker: PhoneCastSpeakerState.ActiveSpeaker): Boolean {
        if (state !is OpState.Idle) return false
        val targetRouteId = speaker.migrationTargetRouteId ?: return false
        val targetName = speaker.migrationTargetName ?: return false
        val migrationSnapshot = gateway.readSnapshot()
        if (!migrationSnapshot.owned) return false
        clearNotice()
        val migrationSurvivors = speaker.migrationSurvivorIds.mapNotNull { survivorId ->
            migrationSnapshot.activeSpeakers.firstOrNull { sameRoute(it.id, survivorId) }?.let { survivingSpeaker ->
                TargetItem(survivingSpeaker.id, survivingSpeaker.name, survivingSpeaker.aliases)
            }
        }
        val migrationTargetAliases = PhoneCastSpeakerState.normalizedAliases(targetRouteId, speaker.migrationTargetAliases)
        if (!gateway.preparePlannedMigration(migrationTargetAliases, targetName, TRANSFER_TIMEOUT_MS)) {
            postNotice("Couldn't move playback to $targetName", isError = true)
            return false
        }
        val transferRequestProgress = OpState.Migrating(
            removedRouteId = speaker.id,
            removedName = speaker.name,
            sourceSessionToken = migrationSnapshot.sessionToken,
            targetRouteId = targetRouteId,
            targetName = targetName,
            targetAliases = migrationTargetAliases,
            expectedPlaying = migrationSnapshot.isRemotePlaying,
            phase = MigrationPhase.REQUESTING_TRANSFER,
            remainingSurvivors = migrationSurvivors,
            totalSurvivors = migrationSurvivors.size,
            reconnectedSurvivors = 0,
            inFlightSurvivor = null,
            deadlineMs = clockMs() + TRANSFER_TIMEOUT_MS
        )
        state = transferRequestProgress
        gateway.setActiveDiscoveryEnabled(true)
        if (!gateway.selectAxRoute(targetRouteId)) {
            gateway.cancelPlannedMigration()
            finishOp("Couldn't move playback to $targetName", isError = true)
            return false
        }
        val destinationVerificationProgress = transferRequestProgress.copy(phase = MigrationPhase.VERIFYING_DESTINATION)
        setState(destinationVerificationProgress, TRANSFER_TIMEOUT_MS)
        return true
    }

    /**
     * Waits for the source Cast session's termination callback before starting local audio.
     * A replacement Cast session blocks handoff. Local playback must then be confirmed ready.
     */
    fun requestLocalHandoff(stationId: String, stationName: String): Boolean {
        if (stationId.isBlank()) return false
        if (state !is OpState.Idle) interruptForSupersedingAction()
        val handoffSnapshot = gateway.readSnapshot()
        if (!handoffSnapshot.owned) return false
        val castSourceToken = if (handoffSnapshot.rawCastSessionToken != 0) {
            handoffSnapshot.rawCastSessionToken
        } else {
            handoffSnapshot.sessionToken
        }
        if (castSourceToken == 0) return false
        clearNotice()
        val castShutdownProgress = OpState.LocalHandoff(
            sourceSessionToken = castSourceToken,
            targetStationId = stationId,
            targetStationName = stationName,
            phase = LocalHandoffPhase.ENDING_CAST,
            deadlineMs = clockMs() + CAST_END_HANDOFF_TIMEOUT_MS
        )
        setState(castShutdownProgress, CAST_END_HANDOFF_TIMEOUT_MS)
        val castShutdownRequested = runCatching { gateway.endCastForLocalHandoff() }.getOrDefault(false)
        if (!castShutdownRequested) {
            finishOp("Couldn't stop Cast session", isError = true)
            return false
        }
        // Session termination can arrive before the shutdown request returns.
        onEnvironmentChanged()
        return true
    }

    fun onLocalHandoffPlaybackUpdate(
        isActuallyPlaying: Boolean,
        playbackState: Int,
        playWhenReady: Boolean,
        hasError: Boolean,
        currentStationId: String?
    ) {
        val localHandoffOperation = state as? OpState.LocalHandoff ?: return
        if (localHandoffOperation.phase != LocalHandoffPhase.STARTING_LOCAL) return
        if (hasError) {
            finishOp("Couldn't resume playback on this device", isError = true)
            return
        }
        // Buffering alone cannot complete handoff; a later playback error must still be observed.
        val localPlaybackConfirmed = currentStationId == localHandoffOperation.targetStationId &&
            (isActuallyPlaying || (playWhenReady && playbackState == Player.STATE_READY))
        if (localPlaybackConfirmed) {
            finishOp(message = null, isError = false)
        }
    }

    fun interruptForSupersedingAction() {
        val interruptedOperation = state
        if (interruptedOperation is OpState.Migrating || interruptedOperation is OpState.Switching) {
            gateway.cancelPlannedMigration()
        }
        if (interruptedOperation !is OpState.Idle) {
            cancelSpeakerOperationTimeout?.invoke()
            cancelSpeakerOperationTimeout = null
            speakerOperationGeneration += 1
            state = OpState.Idle
            gateway.setActiveDiscoveryEnabled(false)
            gateway.onStateChanged()
        }
    }

    fun onEnvironmentChanged() {
        val activeSpeakerOperation = state
        if (activeSpeakerOperation is OpState.Idle) return
        val environmentSnapshot = gateway.readSnapshot()
        when (activeSpeakerOperation) {
            is OpState.Adding -> handleAddingUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.Removing -> handleRemovingUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.BulkAdding -> handleBulkAddingUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.Switching -> handleSwitchingUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.Migrating -> handleMigratingUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.LocalHandoff -> handleLocalHandoffEnvUpdate(activeSpeakerOperation, environmentSnapshot)
            is OpState.Idle -> Unit
        }
    }

    private fun handleLocalHandoffEnvUpdate(op: OpState.LocalHandoff, snap: EnvironmentSnapshot) {
        if (op.phase != LocalHandoffPhase.ENDING_CAST) return
        if (snap.rawCastSessionToken != 0 && snap.rawCastSessionToken != op.sourceSessionToken) {
            // A replacement receiver session prevents local playback from starting.
            finishOp("Couldn't stop Cast session", isError = true)
            return
        }
        if (snap.rawCastSessionToken == op.sourceSessionToken) {
            // Keep waiting while the original Cast session remains connected.
            return
        }
        if (op.sourceSessionToken !in snap.endedCastSessionTokens) {
            // A missing session snapshot does not substitute for its termination callback.
            return
        }
        val localStartupProgress = op.copy(
            phase = LocalHandoffPhase.STARTING_LOCAL,
            deadlineMs = clockMs() + HANDOFF_TIMEOUT_MS
        )
        setState(localStartupProgress, HANDOFF_TIMEOUT_MS)
        val localPlaybackStarted = runCatching { gateway.startLocalPlayback(op.targetStationId) }.getOrDefault(false)
        if (!localPlaybackStarted) {
            finishOp("Couldn't resume playback on this device", isError = true)
        }
    }

    private fun handleAddingUpdate(op: OpState.Adding, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Couldn't confirm adding ${op.name}", isError = true)
            return
        }
        if (snap.activeSpeakers.any { sameRoute(it.id, op.routeId) }) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleRemovingUpdate(op: OpState.Removing, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Couldn't confirm removing ${op.name}", isError = true)
            return
        }
        if (snap.isIndividualMembershipKnown && snap.activeSpeakers.none { sameRoute(it.id, op.routeId) }) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleBulkAddingUpdate(op: OpState.BulkAdding, snap: EnvironmentSnapshot) {
        if (!snap.owned || snap.sessionToken != op.sessionToken) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = true)
            return
        }
        val pendingAddTarget = op.inFlight
        if (pendingAddTarget != null) {
            if (snap.activeSpeakers.any { sameRoute(it.id, pendingAddTarget.routeId) }) {
                val confirmedBulkAddProgress = op.copy(completedCount = op.completedCount + 1, inFlight = null)
                if (confirmedBulkAddProgress.cancelledRemaining || confirmedBulkAddProgress.remainingQueue.isEmpty()) {
                    val bulkAddIncomplete = confirmedBulkAddProgress.completedCount < confirmedBulkAddProgress.totalCount
                    finishOp(
                        message = if (bulkAddIncomplete || confirmedBulkAddProgress.cancelledRemaining) {
                            "Added ${confirmedBulkAddProgress.completedCount} of ${confirmedBulkAddProgress.totalCount} speakers"
                        } else null,
                        isError = bulkAddIncomplete && !confirmedBulkAddProgress.cancelledRemaining
                    )
                } else {
                    advanceBulkAdd(confirmedBulkAddProgress, snap)
                }
            }
            return
        }
        advanceBulkAdd(op, snap)
    }

    private fun advanceBulkAdd(op: OpState.BulkAdding, snap: EnvironmentSnapshot) {
        if (op.cancelledRemaining) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = false)
            return
        }
        val bulkAddControllerId = snap.controllerId
        if (!snap.owned || bulkAddControllerId == null) {
            finishOp("Added ${op.completedCount} of ${op.totalCount} speakers", isError = true)
            return
        }
        val pendingAddTargets = ArrayDeque(op.remainingQueue)
        var confirmedAddCount = op.completedCount
        while (pendingAddTargets.isNotEmpty()) {
            val nextAddTarget = pendingAddTargets.removeFirst()
            if (snap.activeSpeakers.any { sameRoute(it.id, nextAddTarget.routeId) }) {
                confirmedAddCount += 1
                continue
            }
            if (snap.addableSpeakers.none { sameRoute(it.id, nextAddTarget.routeId) }) {
                continue
            }
            if (gateway.selectMr2Route(bulkAddControllerId, nextAddTarget.routeId)) {
                val awaitingAddConfirmation = op.copy(
                    remainingQueue = pendingAddTargets.toList(),
                    completedCount = confirmedAddCount,
                    inFlight = nextAddTarget,
                    deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
                )
                setState(awaitingAddConfirmation, MEMBER_OP_TIMEOUT_MS)
                return
            }
        }
        val bulkAddIncomplete = confirmedAddCount < op.totalCount
        finishOp(
            message = if (bulkAddIncomplete) "Added $confirmedAddCount of ${op.totalCount} speakers" else null,
            isError = bulkAddIncomplete
        )
    }

    private fun handleSwitchingUpdate(op: OpState.Switching, snap: EnvironmentSnapshot) {
        if (!snap.isMigrationTargetSession && !snap.plannedMigrationActive) {
            finishOp("Couldn't switch playback to ${op.name}", isError = true)
            return
        }
        if (!snap.owned) return
        // A replacement session must match the requested destination.
        if (snap.sessionToken != op.sourceSessionToken && !snap.isMigrationTargetSession &&
            !matchesTargetDestination(snap, op.targetAliases)
        ) {
            gateway.cancelPlannedMigration()
            finishOp("Couldn't switch playback to ${op.name}", isError = true)
            return
        }
        // Complete only after destination identity and playback intent are confirmed.
        if (snap.isMigrationTargetSession &&
            snap.isRemotePlaying == op.expectedPlaying &&
            matchesTargetDestination(snap, op.targetAliases)
        ) {
            finishOp(message = null, isError = false)
        }
    }

    private fun handleMigratingUpdate(op: OpState.Migrating, snap: EnvironmentSnapshot) {
        when (op.phase) {
            MigrationPhase.REQUESTING_TRANSFER -> Unit
            MigrationPhase.VERIFYING_DESTINATION -> {
                if (!snap.isMigrationTargetSession && !snap.plannedMigrationActive) {
                    finishOp("Couldn't move playback to ${op.targetName}", isError = true)
                    return
                }
                if (!snap.owned) return
                // A replacement session must match the requested destination.
                if (snap.sessionToken != op.sourceSessionToken && !snap.isMigrationTargetSession &&
                    !matchesTargetDestination(snap, op.targetAliases)
                ) {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't move playback to ${op.targetName}", isError = true)
                    return
                }
                val migrationDestinationConfirmed = snap.isMigrationTargetSession &&
                    snap.isRemotePlaying == op.expectedPlaying &&
                    matchesTargetDestination(snap, op.targetAliases)
                if (!migrationDestinationConfirmed) return

                // Only a nonempty list of individual members can confirm removal.
                if (!snap.isIndividualMembershipKnown || snap.activeSpeakers.isEmpty()) return
                val removedSpeakerAbsent = snap.activeSpeakers.none {
                    sameRoute(it.id, op.removedRouteId) ||
                        PhoneCastSpeakerState.routeMatchesAliases(it.id, it.aliases, setOf(op.removedRouteId))
                }
                if (!removedSpeakerAbsent) return

                // Count survivors already connected before issuing restoration requests.
                val presentSurvivorCount = op.remainingSurvivors.count { survivor ->
                    snap.activeSpeakers.any { active ->
                        sameRoute(active.id, survivor.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, survivor.aliases)
                    }
                }
                val missingSurvivors = op.remainingSurvivors.filter { survivor ->
                    snap.activeSpeakers.none { active ->
                        sameRoute(active.id, survivor.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, survivor.aliases)
                    }
                }
                if (missingSurvivors.isEmpty()) {
                    finishOp(message = null, isError = false)
                    return
                }
                val survivorRestoreProgress = op.copy(
                    sourceSessionToken = snap.sessionToken,
                    phase = MigrationPhase.READDING_SURVIVORS,
                    remainingSurvivors = missingSurvivors,
                    reconnectedSurvivors = op.reconnectedSurvivors + presentSurvivorCount,
                    inFlightSurvivor = null,
                    deadlineMs = clockMs() + SURVIVOR_READY_TIMEOUT_MS
                )
                advanceSurvivorReadd(survivorRestoreProgress, snap)
            }
            MigrationPhase.READDING_SURVIVORS -> {
                if (!snap.owned || snap.sessionToken != op.sourceSessionToken) {
                    finishOp(
                        "Moved playback to ${op.targetName} (${op.reconnectedSurvivors} of ${op.totalSurvivors} other speakers reconnected)",
                        isError = true
                    )
                    return
                }
                val pendingSurvivor = op.inFlightSurvivor
                if (pendingSurvivor != null) {
                    val survivorConfirmed = snap.isIndividualMembershipKnown && snap.activeSpeakers.any { active ->
                        sameRoute(active.id, pendingSurvivor.routeId) ||
                            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, pendingSurvivor.aliases)
                    }
                    if (survivorConfirmed) {
                        val confirmedSurvivorProgress = op.copy(
                            reconnectedSurvivors = op.reconnectedSurvivors + 1,
                            inFlightSurvivor = null
                        )
                        advanceSurvivorReadd(confirmedSurvivorProgress, snap)
                    }
                    return
                }
                advanceSurvivorReadd(op, snap)
            }
        }
    }

    private fun advanceSurvivorReadd(op: OpState.Migrating, snap: EnvironmentSnapshot) {
        val pendingSurvivors = ArrayDeque(op.remainingSurvivors)
        var restoredSurvivorCount = op.reconnectedSurvivors
        while (pendingSurvivors.isNotEmpty()) {
            val nextSurvivor = pendingSurvivors.first()
            val survivorAlreadyPresent = snap.isIndividualMembershipKnown && snap.activeSpeakers.any { active ->
                sameRoute(active.id, nextSurvivor.routeId) ||
                    PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, nextSurvivor.aliases)
            }
            if (survivorAlreadyPresent) {
                pendingSurvivors.removeFirst()
                restoredSurvivorCount += 1
                continue
            }
            val survivorControllerId = snap.controllerId
            val selectableSurvivor = snap.addableSpeakers.firstOrNull { candidateSpeaker ->
                sameRoute(candidateSpeaker.id, nextSurvivor.routeId) ||
                    PhoneCastSpeakerState.routeMatchesAliases(candidateSpeaker.id, candidateSpeaker.aliases, nextSurvivor.aliases)
            }
            if (survivorControllerId == null || selectableSurvivor == null) {
                // Discovery may still expose the controller or route within the existing wait.
                val awaitingSurvivorAvailability = op.copy(
                    remainingSurvivors = pendingSurvivors.toList(),
                    reconnectedSurvivors = restoredSurvivorCount,
                    inFlightSurvivor = null
                )
                if (state != awaitingSurvivorAvailability) {
                    val survivorWaitRemainingMs = (awaitingSurvivorAvailability.deadlineMs - clockMs()).coerceAtLeast(1L)
                    setState(awaitingSurvivorAvailability, survivorWaitRemainingMs)
                }
                return
            }
            pendingSurvivors.removeFirst()
            if (gateway.selectMr2Route(survivorControllerId, selectableSurvivor.id)) {
                val awaitingSurvivorConfirmation = op.copy(
                    remainingSurvivors = pendingSurvivors.toList(),
                    reconnectedSurvivors = restoredSurvivorCount,
                    inFlightSurvivor = nextSurvivor.copy(routeId = selectableSurvivor.id),
                    deadlineMs = clockMs() + MEMBER_OP_TIMEOUT_MS
                )
                setState(awaitingSurvivorConfirmation, MEMBER_OP_TIMEOUT_MS)
                return
            }
        }
        val survivorRestoreIncomplete = restoredSurvivorCount < op.totalSurvivors
        finishOp(
            message = if (survivorRestoreIncomplete) {
                "Moved playback to ${op.targetName} ($restoredSurvivorCount of ${op.totalSurvivors} other speakers reconnected)"
            } else null,
            isError = survivorRestoreIncomplete
        )
    }

    private fun handleTimeout(expectedToken: Int) {
        if (speakerOperationGeneration != expectedToken) return
        val expiredSpeakerOperation = state
        val timeoutSnapshot = gateway.readSnapshot()
        when (expiredSpeakerOperation) {
            is OpState.Adding -> {
                if (timeoutSnapshot.owned && timeoutSnapshot.activeSpeakers.any { sameRoute(it.id, expiredSpeakerOperation.routeId) }) {
                    finishOp(null, isError = false)
                } else {
                    finishOp("Couldn't confirm adding ${expiredSpeakerOperation.name}", isError = true)
                }
            }
            is OpState.Removing -> {
                if (timeoutSnapshot.owned && timeoutSnapshot.isIndividualMembershipKnown &&
                    timeoutSnapshot.activeSpeakers.none { sameRoute(it.id, expiredSpeakerOperation.routeId) }
                ) {
                    finishOp(null, isError = false)
                } else {
                    finishOp("Couldn't confirm removing ${expiredSpeakerOperation.name}", isError = true)
                }
            }
            is OpState.BulkAdding -> {
                val confirmedAddCount = if (expiredSpeakerOperation.inFlight != null && timeoutSnapshot.owned &&
                    timeoutSnapshot.activeSpeakers.any { sameRoute(it.id, expiredSpeakerOperation.inFlight.routeId) }
                ) expiredSpeakerOperation.completedCount + 1 else expiredSpeakerOperation.completedCount
                val bulkAddTimeoutProgress = expiredSpeakerOperation.copy(completedCount = confirmedAddCount, inFlight = null)
                if (!bulkAddTimeoutProgress.cancelledRemaining && bulkAddTimeoutProgress.remainingQueue.isNotEmpty() &&
                    timeoutSnapshot.owned && timeoutSnapshot.sessionToken == bulkAddTimeoutProgress.sessionToken
                ) {
                    advanceBulkAdd(bulkAddTimeoutProgress, timeoutSnapshot)
                } else {
                    val bulkAddIncomplete = confirmedAddCount < bulkAddTimeoutProgress.totalCount
                    finishOp(
                        message = "Added $confirmedAddCount of ${bulkAddTimeoutProgress.totalCount} speakers",
                        isError = bulkAddIncomplete && !bulkAddTimeoutProgress.cancelledRemaining
                    )
                }
            }
            is OpState.Switching -> {
                if (timeoutSnapshot.owned && timeoutSnapshot.isMigrationTargetSession &&
                    timeoutSnapshot.isRemotePlaying == expiredSpeakerOperation.expectedPlaying &&
                    matchesTargetDestination(timeoutSnapshot, expiredSpeakerOperation.targetAliases)
                ) {
                    finishOp(null, isError = false)
                } else {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't switch playback to ${expiredSpeakerOperation.name}", isError = true)
                }
            }
            is OpState.Migrating -> {
                if (expiredSpeakerOperation.phase != MigrationPhase.READDING_SURVIVORS) {
                    gateway.cancelPlannedMigration()
                    finishOp("Couldn't move playback to ${expiredSpeakerOperation.targetName}", isError = true)
                } else {
                    val restoredSurvivorCount = if (expiredSpeakerOperation.inFlightSurvivor != null && timeoutSnapshot.owned &&
                        timeoutSnapshot.isIndividualMembershipKnown &&
                        timeoutSnapshot.activeSpeakers.any { active ->
                            sameRoute(active.id, expiredSpeakerOperation.inFlightSurvivor.routeId) ||
                                PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, expiredSpeakerOperation.inFlightSurvivor.aliases)
                        }
                    ) expiredSpeakerOperation.reconnectedSurvivors + 1 else expiredSpeakerOperation.reconnectedSurvivors
                    val survivorTimeoutProgress = expiredSpeakerOperation.copy(
                        reconnectedSurvivors = restoredSurvivorCount,
                        inFlightSurvivor = null
                    )
                    if (survivorTimeoutProgress.inFlightSurvivor == null && survivorTimeoutProgress.remainingSurvivors.isNotEmpty() &&
                        expiredSpeakerOperation.inFlightSurvivor != null && timeoutSnapshot.owned &&
                        timeoutSnapshot.sessionToken == survivorTimeoutProgress.sourceSessionToken
                    ) {
                        advanceSurvivorReadd(
                            survivorTimeoutProgress.copy(deadlineMs = clockMs() + SURVIVOR_READY_TIMEOUT_MS),
                            timeoutSnapshot
                        )
                    } else {
                        finishOp(
                            "Moved playback to ${expiredSpeakerOperation.targetName} ($restoredSurvivorCount of ${expiredSpeakerOperation.totalSurvivors} other speakers reconnected)",
                            isError = restoredSurvivorCount < expiredSpeakerOperation.totalSurvivors
                        )
                    }
                }
            }
            is OpState.LocalHandoff -> {
                val handoffFailureMessage = if (expiredSpeakerOperation.phase == LocalHandoffPhase.ENDING_CAST) {
                    "Couldn't stop Cast session"
                } else {
                    "Couldn't resume playback on this device"
                }
                finishOp(handoffFailureMessage, isError = true)
            }
            is OpState.Idle -> Unit
        }
    }

    private fun setState(newState: OpState, timeoutMs: Long) {
        cancelSpeakerOperationTimeout?.invoke()
        val scheduledOperationGeneration = ++speakerOperationGeneration
        state = newState
        gateway.setActiveDiscoveryEnabled(newState !is OpState.Idle)
        cancelSpeakerOperationTimeout = scheduleDelayed(timeoutMs) { handleTimeout(scheduledOperationGeneration) }
        gateway.onStateChanged()
    }

    private fun finishOp(message: String?, isError: Boolean) {
        cancelSpeakerOperationTimeout?.invoke()
        cancelSpeakerOperationTimeout = null
        speakerOperationGeneration += 1
        state = OpState.Idle
        gateway.setActiveDiscoveryEnabled(false)
        if (!message.isNullOrBlank()) {
            postNotice(message, isError)
        } else {
            gateway.onStateChanged()
        }
    }

    private fun postNotice(message: String, isError: Boolean) {
        cancelStatusNoticeExpiry?.invoke()
        val statusNoticeExpiresAtMs = clockMs() + NOTICE_TTL_MS
        notice = StatusNotice(message, isError, statusNoticeExpiresAtMs)
        cancelStatusNoticeExpiry = scheduleDelayed(NOTICE_TTL_MS) {
            if (notice?.expiresAtMs == statusNoticeExpiresAtMs) {
                notice = null
                gateway.onStateChanged()
            }
        }
        gateway.onUserNotice(message, isError)
        gateway.onStateChanged()
    }

    private fun clearNotice() {
        cancelStatusNoticeExpiry?.invoke()
        cancelStatusNoticeExpiry = null
        notice = null
    }

    private fun matchesTargetDestination(snap: EnvironmentSnapshot, targetAliases: Set<String>): Boolean {
        val destinationDeviceId = snap.deviceId?.takeIf { it.isNotBlank() }
        if (destinationDeviceId != null &&
            PhoneCastSpeakerState.routeMatchesAliases(destinationDeviceId, setOf(destinationDeviceId), targetAliases)
        ) {
            return true
        }
        return snap.activeSpeakers.any { active ->
            PhoneCastSpeakerState.routeMatchesAliases(active.id, active.aliases, targetAliases)
        }
    }

    private fun sameRoute(a: String, b: String): Boolean =
        a == b || (PhoneCastSpeakerState.isVerifiedGmsCastRouteId(a) &&
            PhoneCastSpeakerState.isVerifiedGmsCastRouteId(b) &&
            PhoneCastSpeakerState.canonicalKey(a) == PhoneCastSpeakerState.canonicalKey(b))

    companion object {
        const val MEMBER_OP_TIMEOUT_MS = 8_000L
        const val TRANSFER_TIMEOUT_MS = 15_000L
        const val SURVIVOR_READY_TIMEOUT_MS = 10_000L
        const val CAST_END_HANDOFF_TIMEOUT_MS = 5_000L
        const val HANDOFF_TIMEOUT_MS = 8_000L
        const val NOTICE_TTL_MS = 4_500L
    }
}
