package com.impostorlabs.streamingradio.playback

/** Caller trust must come from verified media-controller identity information. */
internal object MediaControllerAccessPolicy {
    data class Access(
        val controlPlayback: Boolean,
        val editFavorites: Boolean,
        val refreshArtwork: Boolean
    )

    private enum class Capability {
        CONTROL_PLAYBACK,
        EDIT_FAVORITES,
        REFRESH_ARTWORK
    }

    private val applicationCapabilities = Capability.values().toSet()

    private val trustedControllerCapabilities = setOf(
        Capability.CONTROL_PLAYBACK,
        Capability.EDIT_FAVORITES,
        Capability.REFRESH_ARTWORK
    )

    fun access(
        uid: Int,
        packageName: String,
        appUid: Int,
        appPackageName: String,
        trusted: Boolean
    ): Access {
        val matchesApplicationIdentity =
            uid >= 0 && uid == appUid && packageName == appPackageName

        val capabilities = when {
            matchesApplicationIdentity -> applicationCapabilities
            trusted -> trustedControllerCapabilities
            else -> emptySet()
        }

        return Access(
            controlPlayback = Capability.CONTROL_PLAYBACK in capabilities,
            editFavorites = Capability.EDIT_FAVORITES in capabilities,
            refreshArtwork = Capability.REFRESH_ARTWORK in capabilities
        )
    }
}
