package com.impostorlabs.streamingradio.data

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun validPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun migratesLegacyCustomArtFilesPlaylistRouteSortFlagAndDetachedFavoritesSchema() {
        val legacyChannelId = "u_legacy_art"
        val logoCustomDir = File(context.filesDir, "logo-custom").apply { mkdirs() }
        val legacyArtFile = File(logoCustomDir, "legacy_station.png").apply {
            writeBytes(validPngBytes())
        }
        val customArtDir = File(context.filesDir, "custom-art")
        val migratedFile = File(customArtDir, "${PlaylistM3uCodec.stableKey(legacyChannelId)}.png")
        migratedFile.delete()

        context.getSharedPreferences("twinsen_radio", Context.MODE_PRIVATE).edit()
            .putBoolean("sort_by_listening_time", true)
            .putString("active_browse_parent", "/playlist/pl_custom")
            .putString("user_m3u", "https://playlists.example/a,b.m3u")
            .putString("logo_custom_$legacyChannelId", legacyArtFile.absolutePath)
            .putStringSet("favourites", setOf("u_detached_v49"))
            .commit()

        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit()
            .putString("sources", "[]")
            .putString(
                "detached_favorites",
                """[{"id":"u_detached_v49","name":"Old Detached","stream":"https://radio.example/old","kbps":192,"genre":"Soul"}]"""
            )
            .commit()

        try {
            val prefs = AppPreferences(context)
            assertTrue(prefs.mostListenedModeEnabled)
            assertEquals(QueuePlayMode.MOST_LISTENED, prefs.playMode)
            assertEquals("/playlist/pl_custom", prefs.activeBrowseParent)
            assertEquals(listOf("https://playlists.example/a,b.m3u"), prefs.remotePlaylistLinks)
            assertTrue("Legacy custom art file should be copied into custom-art/", migratedFile.isFile)
            assertEquals(migratedFile.absolutePath, prefs.customArtworkPath(legacyChannelId))

            val catalog = StationCatalog.get(context)
            val detached = catalog.starred().single()
            assertEquals("u_detached_v49", detached.channelId)
            assertEquals("https://radio.example/old", detached.streamUri)
            assertEquals(192, detached.availableFeeds().first().bitrateKbps)
        } finally {
            legacyArtFile.delete()
            migratedFile.delete()
        }
    }

    @Test
    fun rejectsCorruptLegacyCustomArtAndRepairsHalfWrittenDestination() {
        val corruptChannelId = "u_corrupt_art"
        val repairedChannelId = "u_repaired_art"
        val logoCustomDir = File(context.filesDir, "logo-custom").apply { mkdirs() }
        val customArtDir = File(context.filesDir, "custom-art").apply { mkdirs() }
        val corruptLegacy = File(logoCustomDir, "corrupt.png").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val validBytes = validPngBytes()
        val validLegacy = File(logoCustomDir, "repaired.png").apply {
            writeBytes(validBytes)
        }
        val corruptDest = File(customArtDir, "${PlaylistM3uCodec.stableKey(corruptChannelId)}.png")
        val repairedDest = File(customArtDir, "${PlaylistM3uCodec.stableKey(repairedChannelId)}.png").apply {
            // Simulate a half-written destination truncated AFTER the PNG IHDR header.
            writeBytes(validBytes.copyOf((validBytes.size / 2).coerceAtLeast(36)))
        }
        val oversizedChannelId = "u_oversized_art"
        val oversizedLegacy = File(logoCustomDir, "oversized.png").apply {
            val oversizedBytes = ByteArray(5 * 1024 * 1024 + 64)
            System.arraycopy(validBytes, 0, oversizedBytes, 0, validBytes.size)
            writeBytes(oversizedBytes)
        }
        val oversizedDest = File(customArtDir, "${PlaylistM3uCodec.stableKey(oversizedChannelId)}.png")
        corruptDest.delete()
        oversizedDest.delete()

        context.getSharedPreferences("twinsen_radio", Context.MODE_PRIVATE).edit()
            .putString("logo_custom_$corruptChannelId", corruptLegacy.absolutePath)
            .putString("logo_custom_$repairedChannelId", validLegacy.absolutePath)
            .putString("logo_custom_$oversizedChannelId", oversizedLegacy.absolutePath)
            .commit()

        try {
            val prefs = AppPreferences(context)
            assertNull(
                "Corrupt legacy art file must not be saved as custom artwork",
                prefs.customArtworkPath(corruptChannelId)
            )
            assertFalse("Corrupt legacy art must not create a file in custom-art/", corruptDest.exists())

            assertNull(
                "Oversized (>5 MB) legacy art exceeding ArtworkAccessPolicy limit must not be migrated",
                prefs.customArtworkPath(oversizedChannelId)
            )
            assertFalse("Oversized legacy art must not create a file in custom-art/", oversizedDest.exists())

            assertEquals(repairedDest.absolutePath, prefs.customArtworkPath(repairedChannelId))
            assertTrue(repairedDest.isFile)
            assertEquals(validBytes.size.toLong(), repairedDest.length())
            assertTrue(
                "No temp files must remain in custom-art/",
                customArtDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }
            )
        } finally {
            corruptLegacy.delete()
            validLegacy.delete()
            oversizedLegacy.delete()
            corruptDest.delete()
            repairedDest.delete()
            oversizedDest.delete()
        }
    }
}
