package com.impostorlabs.streamingradio.data

import android.content.Context
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LegacyUpgradeMigrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearAll() {
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("twinsen_radio", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() = clearAll()

    @Test
    fun migratesV49PreferencesAndCatalogIdentitiesIdempotently() {
        val streamUrl = "https://radio.example/stream-one"
        val playlistUrl = "https://playlists.example/radio.m3u"
        val legacyChannelId = "u_abcdef123456"

        context.getSharedPreferences("twinsen_radio", Context.MODE_PRIVATE).edit()
            .putBoolean("online_artwork_enabled", false)
            .putBoolean("artwork_transitions_enabled", false)
            .putBoolean("enrich_with_album", false)
            .putInt("buffer_profile", 2)
            .putBoolean("most_listened_mode_enabled", true)
            .putString("play_mode", "MOST_LISTENED")
            .putString("active_browse_parent", "/favourites")
            .putStringSet("favourites", setOf(legacyChannelId))
            .putString("recent", "$legacyChannelId\nu_other")
            .putString("preset_order", "$legacyChannelId\nu_other")
            .putLong("listen_ms_$legacyChannelId", 180_000L)
            .putString("logo_custom_$legacyChannelId", "/custom/logo.png")
            .commit()

        val cacheDir = File(context.filesDir, "playlists").apply { mkdirs() }
        val cacheFile = File(cacheDir, "${PlaylistM3uCodec.stableKey(playlistUrl)}.m3u")
        cacheFile.writeText(
            """
            #EXTM3U
            #EXTINF:-1 tvg-logo="https://logos.example/one.png",Legacy Station
            $streamUrl
            """.trimIndent()
        )

        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit()
            .putString(
                "sources",
                """[{"id":"pl_1","url":"$playlistUrl","name":"My List","stationCount":1}]"""
            )
            .putString("stream_ids", """{"$streamUrl":"$legacyChannelId"}""")
            .putString("all_order", "$legacyChannelId\n")
            .putString(
                "detached_favorites",
                """[{"id":"u_detached","name":"Detached FM","streamUrl":"https://radio.example/detached","genre":"Jazz"}]"""
            )
            .commit()

        try {
            val prefs = AppPreferences(context)
            assertFalse(prefs.onlineArtworkEnabled)
            assertFalse(prefs.artworkTransitionsEnabled)
            assertFalse(prefs.showReleaseYear)
            assertEquals(2, prefs.bufferTierIndex)
            assertTrue(prefs.mostListenedModeEnabled)
            assertEquals(QueuePlayMode.MOST_LISTENED, prefs.playMode)
            assertEquals("browse/starred", prefs.activeBrowseParent)
            assertEquals(setOf(legacyChannelId), prefs.starredIds)
            assertEquals(listOf(legacyChannelId, "u_other"), prefs.historyIds)
            assertEquals(listOf(legacyChannelId, "u_other"), prefs.presetOrder)
            assertEquals(180_000L, prefs.listeningTimeMs(legacyChannelId))
            assertEquals("/custom/logo.png", prefs.customArtworkPath(legacyChannelId))

            val catalog = StationCatalog.get(context)
            val all = catalog.all()
            assertEquals(1, all.size)
            assertEquals(legacyChannelId, all.single().channelId)
            assertEquals(listOf(legacyChannelId), catalog.starred().map { it.channelId })

            // Subsequent changes are not overwritten by re-reading legacy prefs.
            prefs.onlineArtworkEnabled = true
            assertTrue(AppPreferences(context).onlineArtworkEnabled)
        } finally {
            cacheFile.delete()
        }
    }
}
