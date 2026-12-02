package com.impostorlabs.streamingradio.playback

/** Describes the navigation and optional controls offered to each media host. */
internal object NativeSessionControls {
    enum class PlayerAction { FAVORITE, SHUFFLE, TRACK_ART, DIAGNOSTIC }

    private enum class Capability {
        EDIT_FAVORITES,
        CHANGE_PLAY_MODE,
        REFRESH_TRACK_ARTWORK,
        END_DIAGNOSTICS
    }

    private enum class ActionPresentation(
        val action: PlayerAction,
        val requires: Capability
    ) {
        FAVORITE(PlayerAction.FAVORITE, Capability.EDIT_FAVORITES),
        SHUFFLE(PlayerAction.SHUFFLE, Capability.CHANGE_PLAY_MODE),
        TRACK_ART(PlayerAction.TRACK_ART, Capability.REFRESH_TRACK_ARTWORK),

        // Retain the existing identifier while making its disable-only role explicit.
        DISABLE_DIAGNOSTICS(PlayerAction.DIAGNOSTIC, Capability.END_DIAGNOSTICS)
    }

    private data class HostPresentation(
        val roots: List<String>,
        val offersArtworkRefresh: Boolean
    )

    private val automotiveHost = HostPresentation(
        roots = listOf(
            StreamingRadioService.ROUTE_CURRENT,
            StreamingRadioService.ROUTE_LISTS
        ),
        offersArtworkRefresh = true
    )

    private val phoneHost = HostPresentation(
        roots = listOf(
            StreamingRadioService.ROUTE_STARRED,
            StreamingRadioService.ROUTE_CATALOG,
            StreamingRadioService.ROUTE_HISTORY,
            StreamingRadioService.ROUTE_CATEGORIES
        ),
        offersArtworkRefresh = false
    )

    @Suppress("UNUSED_PARAMETER")
    fun rootIds(automotive: Boolean, hasFavorites: Boolean): List<String> =
        presentationFor(automotive).roots.toList()

    fun playerActions(
        automotive: Boolean,
        artworkEnabled: Boolean,
        diagnosticMode: Boolean
    ): List<PlayerAction> {
        val host = presentationFor(automotive)
        val capabilities = buildSet {
            add(Capability.EDIT_FAVORITES)
            add(Capability.CHANGE_PLAY_MODE)
            if (host.offersArtworkRefresh && artworkEnabled) {
                add(Capability.REFRESH_TRACK_ARTWORK)
            }
            if (diagnosticMode) {
                add(Capability.END_DIAGNOSTICS)
            }
        }

        return ActionPresentation.entries
            .filter { it.requires in capabilities }
            .map { it.action }
    }

    private fun presentationFor(automotive: Boolean): HostPresentation =
        if (automotive) automotiveHost else phoneHost
}
