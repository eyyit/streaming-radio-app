package com.impostorlabs.streamingradio.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSessionControlsTest {
    @Test
    fun automotiveBrowseStartsWithActiveCollectionThenPlaylists() {
        assertEquals(
            listOf("browse/current", "browse/lists"),
            NativeSessionControls.rootIds(automotive = true, hasFavorites = false)
        )
        assertEquals(
            listOf("browse/current", "browse/lists"),
            NativeSessionControls.rootIds(automotive = true, hasFavorites = true)
        )
    }

    @Test
    fun phoneBrowseTreeRemainsUnchanged() {
        assertEquals(
            listOf("browse/starred", "browse/library", "browse/history", "browse/categories"),
            NativeSessionControls.rootIds(automotive = false, hasFavorites = true)
        )
    }

    @Test
    fun automotivePlayerActionsIncludeShuffleAndRespectArtworkPreference() {
        assertEquals(
            listOf(
                NativeSessionControls.PlayerAction.FAVORITE,
                NativeSessionControls.PlayerAction.SHUFFLE
            ),
            NativeSessionControls.playerActions(
                automotive = true,
                artworkEnabled = false,
                diagnosticMode = false
            )
        )
        assertEquals(
            listOf(
                NativeSessionControls.PlayerAction.FAVORITE,
                NativeSessionControls.PlayerAction.SHUFFLE,
                NativeSessionControls.PlayerAction.TRACK_ART,
                NativeSessionControls.PlayerAction.DIAGNOSTIC
            ),
            NativeSessionControls.playerActions(
                automotive = true,
                artworkEnabled = true,
                diagnosticMode = true
            )
        )
    }

    @Test
    fun phoneActionsIncludeShuffleAndOmitAutomotiveArtworkControl() {
        assertEquals(
            listOf(NativeSessionControls.PlayerAction.FAVORITE,
                NativeSessionControls.PlayerAction.SHUFFLE,
                NativeSessionControls.PlayerAction.DIAGNOSTIC),
            NativeSessionControls.playerActions(
                automotive = false,
                artworkEnabled = true,
                diagnosticMode = true
            )
        )
    }
}
