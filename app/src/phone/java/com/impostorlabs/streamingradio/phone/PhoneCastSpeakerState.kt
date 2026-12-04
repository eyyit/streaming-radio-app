package com.impostorlabs.streamingradio.phone

import java.util.Locale

/** Resolves Cast identities and derives speaker controls from advertised capabilities. */
internal object PhoneCastSpeakerState {
    enum class SpeakerKind { DISPLAY, SPEAKER, GROUP }

    data class RouteRecord(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val volume: Int? = null,
        val volumeMax: Int = 0,
        val subtitle: String? = null,
        val aliases: Set<String> = emptySet(),
        val isAggregateOrGroupRoute: Boolean = false,
        val isDynamicGroupRoute: Boolean = false,
        val isSelectedRoute: Boolean = false,
        val hasWritableVolume: Boolean = false,
        val isVerifiedCastRoute: Boolean = true
    )

    data class Mr2ControllerCandidate(
        val controllerId: String,
        val selectedRouteIds: List<String>,
        val hasCastFeature: Boolean = true
    )

    data class ActiveSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canDeselect: Boolean,
        val volume: Int?,
        val volumeMax: Int,
        val writableAxRouteId: String? = null,
        val writableVolumeMax: Int = 0,
        val migrationTargetRouteId: String? = null,
        val migrationTargetAliases: Set<String> = emptySet(),
        val migrationTargetName: String? = null,
        val migrationSurvivorIds: List<String> = emptyList(),
        val aliases: Set<String> = emptySet(),
        val subtitle: String? = null
    )

    data class AvailableSpeaker(
        val id: String,
        val name: String,
        val kind: SpeakerKind,
        val canAddToGroup: Boolean,
        val subtitle: String?,
        val aliases: Set<String> = emptySet()
    )

    data class Snapshot(
        val activeSpeakers: List<ActiveSpeaker>,
        val addableSpeakers: List<AvailableSpeaker>,
        val switchableSpeakers: List<AvailableSpeaker> = emptyList(),
        val isIndividualMembershipKnown: Boolean = false
    ) {
        val availableSpeakers: List<AvailableSpeaker>
            get() = addableSpeakers + switchableSpeakers
    }

    private const val CAST_PROVIDER_PREFIX = "com.google.android.gms/.cast."
    private val DYNAMIC_GROUP_COUNT_SUFFIX = Regex("\\s+\\+\\s+\\d+$")

    internal fun isEphemeralDynamicGroupName(name: String): Boolean =
        DYNAMIC_GROUP_COUNT_SUFFIX.containsMatchIn(name.trim())

    internal fun isEphemeralDynamicGroupRoute(record: RouteRecord): Boolean =
        record.isDynamicGroupRoute ||
            record.id.endsWith("-groupRoute") ||
            ((record.kind == SpeakerKind.GROUP || record.isAggregateOrGroupRoute) &&
                isEphemeralDynamicGroupName(record.name))

    internal fun cleanIndividualSpeakerName(rawName: String, fallbackName: String? = null): String {
        val trimmed = rawName.trim()
        val fallbackClean = fallbackName?.trim()?.takeIf {
            it.isNotEmpty() && !DYNAMIC_GROUP_COUNT_SUFFIX.containsMatchIn(it)
        }
        if (DYNAMIC_GROUP_COUNT_SUFFIX.containsMatchIn(trimmed)) {
            return fallbackClean ?: trimmed.replace(DYNAMIC_GROUP_COUNT_SUFFIX, "").trim().ifEmpty { trimmed }
        }
        return trimmed
    }

    private data class AliasIndex(
        val cleaned: Set<String>,
        val folded: Set<String>,
        val verifiedDeviceKeys: Set<String>,
        val rawDeviceIds: Set<String>
    )

    /**
     * Visits each supplied identity once. Provider verification uses the cleaned
     * original spelling; case folding is only used for identity comparisons.
     */
    private fun collectAliases(
        primaryId: String?,
        aliases: Iterable<String>
    ): AliasIndex {
        val cleaned = linkedSetOf<String>()
        val folded = linkedSetOf<String>()
        val verifiedDeviceKeys = linkedSetOf<String>()
        val rawDeviceIds = linkedSetOf<String>()

        fun accept(value: String) {
            val identity = value.trim()
            if (identity.isEmpty() || !cleaned.add(identity)) return

            val foldedIdentity = identity.lowercase(Locale.ROOT)
            folded.add(foldedIdentity)
            if (isVerifiedGmsCastRouteId(identity)) {
                verifiedDeviceKeys.add(canonicalKey(identity))
            }
            if (':' !in identity && '/' !in identity) {
                rawDeviceIds.add(foldedIdentity)
                val stripped = foldedIdentity.removeSuffix("-member")
                if (stripped.isNotEmpty() && stripped != foldedIdentity) {
                    rawDeviceIds.add(stripped)
                }
            }
        }

        primaryId?.let(::accept)
        for (alias in aliases) accept(alias)
        return AliasIndex(cleaned, folded, verifiedDeviceKeys, rawDeviceIds)
    }

    private fun Set<String>.overlaps(other: Set<String>): Boolean =
        any { it in other }

    fun canonicalKey(routeId: String): String =
        routeId.trim()
            .substringAfterLast(':')
            .lowercase(Locale.ROOT)
            .removeSuffix("-member")

    fun classifyKind(
        isGroup: Boolean,
        isTvOrDisplay: Boolean,
        description: String? = null
    ): SpeakerKind {
        val advertisedDescription = description.orEmpty().lowercase(Locale.ROOT)
        return when {
            isGroup || "group" in advertisedDescription -> SpeakerKind.GROUP
            isTvOrDisplay ||
                "hub" in advertisedDescription ||
                "display" in advertisedDescription ||
                "tv" in advertisedDescription -> SpeakerKind.DISPLAY
            else -> SpeakerKind.SPEAKER
        }
    }

    fun isVerifiedGmsCastRouteId(routeId: String): Boolean =
        routeId.trim().startsWith(CAST_PROVIDER_PREFIX)

    fun normalizedAliases(
        routeId: String,
        extraAliases: Iterable<String> = emptyList()
    ): Set<String> = collectAliases(routeId, extraAliases).cleaned

    /**
     * Full identities compare without case sensitivity. Device suffixes require
     * verified GMS identities on both sides, or one verified identity paired
     * with a raw device ID.
     */
    fun routeMatchesAliases(
        routeId: String,
        routeAliases: Set<String>,
        targetAliases: Set<String>
    ): Boolean {
        val advertised = collectAliases(routeId, routeAliases)
        val requested = collectAliases(null, targetAliases)

        return advertised.folded.overlaps(requested.folded) ||
            advertised.verifiedDeviceKeys.overlaps(requested.verifiedDeviceKeys) ||
            advertised.verifiedDeviceKeys.overlaps(requested.rawDeviceIds) ||
            requested.verifiedDeviceKeys.overlaps(advertised.rawDeviceIds)
    }

    /**
     * Mutation targets require a unique eligible route. Exact IDs take precedence
     * over full aliases, which take precedence over verified GMS device keys.
     * Ambiguity at a stronger match level cannot be resolved by a weaker one.
     */
    fun matchUniqueVerifiedAxRoute(
        targetId: String,
        targetAliases: Set<String>,
        discoveredAx: List<RouteRecord>,
        excludeRouteId: String? = null,
        requireStandalone: Boolean = false,
        requireWritableVolume: Boolean = false
    ): RouteRecord? {
        val eligibleRoutes = discoveredAx.filter { advertised ->
            advertised.isVerifiedCastRoute &&
                advertised.id != excludeRouteId &&
                (!requireStandalone ||
                    (!advertised.isAggregateOrGroupRoute &&
                        !advertised.isSelectedRoute &&
                        advertised.kind != SpeakerKind.GROUP)) &&
                (!requireWritableVolume ||
                    (advertised.hasWritableVolume && advertised.volumeMax > 0))
        }
        if (eligibleRoutes.isEmpty()) return null

        val exactMatches = eligibleRoutes.filter { it.id == targetId }
        if (exactMatches.isNotEmpty()) return exactMatches.singleOrNull()

        val requested = collectAliases(targetId, targetAliases)
        val advertisedRoutes = eligibleRoutes.map { route ->
            route to collectAliases(route.id, route.aliases)
        }

        val aliasMatches = advertisedRoutes.filter { (_, advertised) ->
            advertised.folded.overlaps(requested.folded)
        }
        if (aliasMatches.isNotEmpty()) return aliasMatches.singleOrNull()?.first

        return advertisedRoutes.filter { (_, advertised) ->
            advertised.verifiedDeviceKeys.overlaps(requested.verifiedDeviceKeys)
        }.singleOrNull()?.first
    }

    /** A controller must advertise Cast support and a verified GMS selected route. */
    fun matchMr2ControllerId(
        candidates: List<Mr2ControllerCandidate>,
        castDeviceId: String?,
        verifiedAxMemberIds: Set<String>
    ): String? {
        val eligibleControllers = candidates.filter { advertised ->
            advertised.hasCastFeature &&
                advertised.selectedRouteIds.any(::isVerifiedGmsCastRouteId)
        }
        if (eligibleControllers.isEmpty()) return null

        val requestedDeviceKey = castDeviceId
            ?.takeUnless { it.isBlank() }
            ?.let(::canonicalKey)

        if (requestedDeviceKey != null) {
            val deviceMatches = eligibleControllers.filter { advertised ->
                advertised.selectedRouteIds.any { advertisedId ->
                    isVerifiedGmsCastRouteId(advertisedId) &&
                        (canonicalKey(advertisedId) == requestedDeviceKey ||
                            advertisedId.endsWith(":$castDeviceId"))
                }
            }
            if (deviceMatches.isNotEmpty()) {
                return deviceMatches.singleOrNull()?.controllerId
            }
        }

        val requestedMemberKeys = linkedSetOf<String>()
        for (memberId in verifiedAxMemberIds) {
            if (memberId.isNotBlank()) requestedMemberKeys.add(canonicalKey(memberId))
        }
        if (requestedMemberKeys.isEmpty()) return null

        return eligibleControllers.filter { advertised ->
            advertised.selectedRouteIds.any { advertisedId ->
                isVerifiedGmsCastRouteId(advertisedId) &&
                    canonicalKey(advertisedId) in requestedMemberKeys
            }
        }.singleOrNull()?.controllerId
    }

    /**
     * Suffix matching can supply display information without establishing an
     * identity suitable for volume writes or transfers.
     */
    private fun uniqueDisplayRoute(
        requestedId: String,
        advertisedRoutes: List<RouteRecord>
    ): RouteRecord? {
        val requestedKey = canonicalKey(requestedId)
        return advertisedRoutes.filter {
            canonicalKey(it.id) == requestedKey
        }.singleOrNull()
    }

    private fun selectedMr2Speaker(
        selected: RouteRecord,
        canDeselect: Boolean,
        advertisedRoutes: List<RouteRecord>
    ): ActiveSpeaker {
        val verifiedRoute = matchUniqueVerifiedAxRoute(
            targetId = selected.id,
            targetAliases = selected.aliases,
            discoveredAx = advertisedRoutes
        )
        val volumeRoute = matchUniqueVerifiedAxRoute(
            targetId = selected.id,
            targetAliases = selected.aliases,
            discoveredAx = advertisedRoutes,
            requireWritableVolume = true
        )
        val displayRoute = verifiedRoute ?: uniqueDisplayRoute(selected.id, advertisedRoutes)
        val displayedMaximum = when {
            volumeRoute != null && volumeRoute.volumeMax > 0 -> volumeRoute.volumeMax
            displayRoute != null && displayRoute.volumeMax > 0 -> displayRoute.volumeMax
            else -> selected.volumeMax
        }
        val displayedVolume = volumeRoute?.volume ?: displayRoute?.volume ?: selected.volume
        val trustedAliases = normalizedAliases(
            selected.id,
            sequence {
                yieldAll(selected.aliases)
                if (verifiedRoute != null) {
                    yieldAll(verifiedRoute.aliases)
                    yield(verifiedRoute.id)
                }
            }.asIterable()
        )

        val cleanName = if (selected.kind != SpeakerKind.GROUP && !selected.isAggregateOrGroupRoute) {
            cleanIndividualSpeakerName(selected.name, displayRoute?.name)
        } else {
            selected.name
        }
        val cleanSubtitle = selected.subtitle
            ?: displayRoute?.subtitle?.takeUnless { it.equals("Speaker group", ignoreCase = true) }

        return ActiveSpeaker(
            id = selected.id,
            name = cleanName,
            kind = selected.kind,
            canDeselect = canDeselect,
            volume = displayedVolume?.takeIf { displayedMaximum > 0 },
            volumeMax = displayedMaximum,
            writableAxRouteId = volumeRoute?.id,
            writableVolumeMax = volumeRoute?.volumeMax ?: 0,
            aliases = trustedAliases,
            subtitle = cleanSubtitle
        )
    }

    private fun selectedAxSpeaker(selected: RouteRecord): ActiveSpeaker {
        val volumeWritable = selected.isVerifiedCastRoute && selected.hasWritableVolume
        return ActiveSpeaker(
            id = selected.id,
            name = selected.name,
            kind = selected.kind,
            canDeselect = false,
            volume = selected.volume?.takeIf { selected.volumeMax > 0 },
            volumeMax = selected.volumeMax,
            writableAxRouteId = selected.id.takeIf {
                volumeWritable && selected.volumeMax > 0
            },
            writableVolumeMax = if (volumeWritable) selected.volumeMax else 0,
            aliases = normalizedAliases(selected.id, selected.aliases),
            subtitle = selected.subtitle
        )
    }

    private fun fallbackSpeaker(
        advertisedRoutes: List<RouteRecord>,
        selectedRouteId: String?,
        deviceName: String?,
        deviceId: String?
    ): ActiveSpeaker? {
        val selectedRoute = selectedRouteId?.let { requestedId ->
            advertisedRoutes.firstOrNull { it.id == requestedId }
                ?: uniqueDisplayRoute(requestedId, advertisedRoutes)
        }
        if (selectedRoute != null) return selectedAxSpeaker(selectedRoute)
        if (deviceName.isNullOrBlank()) return null

        val identity = deviceId?.takeUnless { it.isBlank() } ?: deviceName
        return ActiveSpeaker(
            id = identity,
            name = deviceName,
            kind = SpeakerKind.SPEAKER,
            canDeselect = false,
            volume = null,
            volumeMax = 0,
            aliases = normalizedAliases(identity)
        )
    }

    /**
     * A member that cannot be deselected needs another active member with a
     * unique standalone destination. Preserve active-member order when choosing.
     */
    private fun withMigrationDestination(
        departingIndex: Int,
        members: List<ActiveSpeaker>,
        advertisedRoutes: List<RouteRecord>,
        selectedRouteId: String?
    ): ActiveSpeaker {
        val departing = members[departingIndex]
        if (departing.canDeselect || members.size < 2) return departing

        for ((survivorIndex, survivor) in members.withIndex()) {
            if (survivorIndex == departingIndex) continue

            val destination = matchUniqueVerifiedAxRoute(
                targetId = survivor.id,
                targetAliases = survivor.aliases,
                discoveredAx = advertisedRoutes,
                excludeRouteId = selectedRouteId,
                requireStandalone = true
            ) ?: continue

            val destinationAliases = normalizedAliases(
                destination.id,
                sequence {
                    yieldAll(destination.aliases)
                    yieldAll(survivor.aliases)
                    yield(survivor.id)
                }.asIterable()
            )
            val remainingIds = members
                .filter { it.id != departing.id && it.id != survivor.id }
                .map { it.id }

            return departing.copy(
                migrationTargetRouteId = destination.id,
                migrationTargetAliases = destinationAliases,
                migrationTargetName = survivor.name,
                migrationSurvivorIds = remainingIds
            )
        }
        return departing
    }

    private fun availableSpeaker(
        advertised: RouteRecord,
        canAdd: Boolean
    ): AvailableSpeaker = AvailableSpeaker(
        id = advertised.id,
        name = advertised.name,
        kind = advertised.kind,
        canAddToGroup = canAdd,
        subtitle = advertised.subtitle,
        aliases = normalizedAliases(advertised.id, advertised.aliases)
    )

    /** Keeps selection order and separates group additions from switch destinations. */
    fun build(
        selectedMr2: List<RouteRecord>,
        deselectableIds: Set<String>,
        selectableMr2: List<RouteRecord>,
        discoveredAx: List<RouteRecord>,
        selectedAxId: String?,
        fallbackActiveName: String?,
        fallbackActiveId: String?
    ): Snapshot {
        val removableKeys = deselectableIds.mapTo(linkedSetOf(), ::canonicalKey)
        val selectedKeys = linkedSetOf<String>()
        val members = mutableListOf<ActiveSpeaker>()

        for (selected in selectedMr2) {
            val selectedKey = canonicalKey(selected.id)
            if (!selectedKeys.add(selectedKey)) continue

            members.add(
                selectedMr2Speaker(
                    selected = selected,
                    canDeselect = selected.id in deselectableIds || selectedKey in removableKeys,
                    advertisedRoutes = discoveredAx
                )
            )
        }

        // Only MR2's complete selection can establish individual membership.
        val membershipKnown = members.isNotEmpty() && selectedMr2.none {
            it.isAggregateOrGroupRoute || it.kind == SpeakerKind.GROUP
        }

        if (members.isEmpty()) {
            val fallback = fallbackSpeaker(
                advertisedRoutes = discoveredAx,
                selectedRouteId = selectedAxId,
                deviceName = fallbackActiveName,
                deviceId = fallbackActiveId
            )
            if (fallback != null) {
                members.add(fallback)
                selectedKeys.add(canonicalKey(fallback.id))
            }
        }

        val activeSpeakers = members.indices.map { index ->
            withMigrationDestination(
                departingIndex = index,
                members = members,
                advertisedRoutes = discoveredAx,
                selectedRouteId = selectedAxId
            )
        }

        val unavailableKeys = linkedSetOf<String>()
        selectedAxId?.let { unavailableKeys.add(canonicalKey(it)) }
        unavailableKeys.addAll(selectedKeys)

        val additions = mutableListOf<AvailableSpeaker>()
        for (advertised in selectableMr2) {
            if (unavailableKeys.add(canonicalKey(advertised.id))) {
                additions.add(availableSpeaker(advertised, canAdd = true))
            }
        }

        val switches = mutableListOf<AvailableSpeaker>()
        for (advertised in discoveredAx) {
            // Never surface ephemeral active Cast dynamic group routes (`...-groupRoute` or `"Speaker + 1"`) in Switch list.
            if (isEphemeralDynamicGroupRoute(advertised)) continue
            if (unavailableKeys.add(canonicalKey(advertised.id))) {
                switches.add(availableSpeaker(advertised, canAdd = false))
            }
        }

        return Snapshot(
            activeSpeakers = activeSpeakers,
            addableSpeakers = additions,
            switchableSpeakers = switches,
            isIndividualMembershipKnown = membershipKnown
        )
    }
}
