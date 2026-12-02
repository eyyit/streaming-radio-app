package com.impostorlabs.streamingradio.playback

/** Caller trust must come from verified media-controller identity information. */
internal object MediaControllerAccessPolicy {
    data class Access(
        val controlPlayback: Boolean,
        val editFavorites: Boolean,
        val refreshArtwork: Boolean,
        val toggleDiagnostics: Boolean
    )

    private enum class Capability {
        CONTROL_PLAYBACK,
        EDIT_FAVORITES,
        REFRESH_ARTWORK,
        ENABLE_DIAGNOSTICS,
        DISABLE_DIAGNOSTICS
    }

    private val applicationCapabilities = Capability.values().toSet()

    private val trustedControllerCapabilities = setOf(
        Capability.CONTROL_PLAYBACK,
        Capability.EDIT_FAVORITES,
        Capability.REFRESH_ARTWORK,
        Capability.DISABLE_DIAGNOSTICS
    )

    fun access(
        uid: Int,
        packageName: String,
        appUid: Int,
        appPackageName: String,
        trusted: Boolean,
        diagnosticsEnabled: Boolean
    ): Access {
        val matchesApplicationIdentity =
            uid >= 0 && uid == appUid && packageName == appPackageName

        val capabilities = when {
            matchesApplicationIdentity -> applicationCapabilities
            trusted -> trustedControllerCapabilities
            else -> emptySet()
        }

        // External trust permits stopping collection, never starting additional collection.
        val requestedDiagnosticAction = if (diagnosticsEnabled) {
            Capability.DISABLE_DIAGNOSTICS
        } else {
            Capability.ENABLE_DIAGNOSTICS
        }

        return Access(
            controlPlayback = Capability.CONTROL_PLAYBACK in capabilities,
            editFavorites = Capability.EDIT_FAVORITES in capabilities,
            refreshArtwork = Capability.REFRESH_ARTWORK in capabilities,
            toggleDiagnostics = requestedDiagnosticAction in capabilities
        )
    }
}
