package com.impostorlabs.streamingradio.data

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class ImportedPlaylistTest {
    private val body = "#EXTM3U\n#EXTINF:-1,Example station\nhttps://radio.example/live\n"
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun fresh() = StationCatalog(context) {
        error("Unexpected remote playlist fetch: $it")
    }

    @Test fun localImportsAreSeparatePersistedSourcesAndNeverRemoteRefresh() = runBlocking {
        val repo = fresh()
        val first = repo.saveLocalPlaylist("First", body)
        val second = repo.saveLocalPlaylist("Second", body.replace("/live", "/other"))
        assertTrue(first.isLocal)
        assertTrue(second.isLocal)
        assertNotEquals(first.url, second.url)
        assertEquals(2, repo.playlists().size)
        assertEquals(1, repo.sourceStations(first.id).size)
        assertTrue(PlaylistLibrary.remoteSources(repo.playlists()).isEmpty())
        repo.syncRemotePlaylists(force = true)
        assertEquals(0, repo.lastRefreshFailureCount)
        val restarted = fresh()
        assertEquals(listOf("First", "Second"), restarted.playlists().map { it.name })
        assertEquals(1, restarted.sourceStations(first.id).size)
        assertTrue(restarted.renameLocalPlaylist("Renamed", first.id))
        assertEquals(listOf("Renamed", "Second"), restarted.playlists().map { it.name })
        val cacheDirectory = java.io.File(context.filesDir, "playlists")
        val firstCache = java.io.File(cacheDirectory, PlaylistM3uCodec.stableKey(first.url) + ".m3u")
        val secondCache = java.io.File(cacheDirectory, PlaylistM3uCodec.stableKey(second.url) + ".m3u")
        assertTrue(firstCache.exists())
        assertTrue(secondCache.exists())
        assertTrue(restarted.removePlaylist(first.id))
        assertFalse(firstCache.exists())
        assertTrue(secondCache.exists())
        val afterRemoval = fresh()
        assertEquals(1, afterRemoval.playlists().size)
        assertEquals(listOf(second.id), afterRemoval.playlists().map { it.id })
        assertEquals(1, afterRemoval.sourceStations(second.id).size)
        assertFalse(afterRemoval.playlists().any { it.id == first.id })
    }

    @Test fun badOrOversizedFileCannotReplaceExistingLibrary() = runBlocking {
        val repo = fresh()
        repo.saveLocalPlaylist("Keep me", body)
        val before = repo.playlists()
        for (candidate in listOf(
            "#EXTM3U",
            "#EXTM3U\n#EXT-X-TARGETDURATION:6",
            "x".repeat(CatalogLimits.MAX_BYTES + 1)
        )) {
            val failure = runCatching { repo.saveLocalPlaylist("Bad", candidate) }.exceptionOrNull()
            assertTrue("Expected invalid playlist rejection", failure is IllegalArgumentException)
            assertEquals(before, repo.playlists())
            assertEquals(before, fresh().playlists())
        }
    }

    @Test fun importedSourcesStillEnforceSourceLimitAndRejectArbitraryLocalPaths() = runBlocking {
        val repo = fresh()
        repeat(CatalogLimits.MAX_SOURCES) { repo.saveLocalPlaylist("List $it", body) }
        val failure = runCatching { repo.saveLocalPlaylist("Too many", body) }.exceptionOrNull()
        assertTrue("Expected source cap rejection", failure is IllegalArgumentException)
        assertEquals(CatalogLimits.MAX_SOURCES, fresh().playlists().size)
        for (url in listOf(
            "local:imported:../../../etc/passwd",
            "local:imported:bad",
            "local:imported:12345678-1234-1234-1234-123456789abg"
        )) {
            assertFalse(PlaylistLibrary.isLocalSnapshot(url))
        }
    }

    @Test fun validatedEditPreservesLatestSourceOrder() = runBlocking {
        val validationStarted = CompletableDeferred<Unit>()
        val finishValidation = CompletableDeferred<Unit>()
        val repo = StationCatalog(context) {
            validationStarted.complete(Unit)
            finishValidation.await()
            body
        }
        val urls = listOf("https://radio.example/a", "https://radio.example/b", "https://radio.example/c")
        repo.replaceRemotePlaylists(urls)
        val target = repo.playlists()[1]
        val edit = async { repo.savePlaylist("Edited", target.url, target.id) }
        validationStarted.await()
        val reordered = listOf(urls[2], urls[0], urls[1])
        repo.replaceRemotePlaylists(reordered)
        finishValidation.complete(Unit)
        assertEquals(target.id, edit.await().id)
        assertEquals(reordered, repo.playlists().map { it.url })
    }

    @Test fun validatedEditDoesNotRecreateRemovedSource() = runBlocking {
        val validationStarted = CompletableDeferred<Unit>()
        val finishValidation = CompletableDeferred<Unit>()
        val repo = StationCatalog(context) {
            validationStarted.complete(Unit)
            finishValidation.await()
            body
        }
        repo.replaceRemotePlaylists(listOf("https://radio.example/playlist"))
        val target = repo.playlists().single()
        val edit = async { runCatching { repo.savePlaylist("Edited", target.url, target.id) } }
        validationStarted.await()
        assertTrue(repo.removePlaylist(target.id))
        finishValidation.complete(Unit)
        assertTrue(edit.await().isFailure)
        assertTrue(fresh().playlists().isEmpty())
    }

    @Test fun mostListenedModeOrdersAllAndStarredAndRestoresSavedOrderWhenDisabled() = runBlocking {
        val repo = fresh()
        val prefs = AppPreferences(context)
        try {
            val playlist = repo.saveLocalPlaylist(
                "Stations",
                "#EXTM3U\n#EXTINF:-1,Alpha\nhttps://radio.example/a\n#EXTINF:-1,Beta\nhttps://radio.example/b\n#EXTINF:-1,Gamma\nhttps://radio.example/c\n"
            )
            val initial = repo.all()
            assertEquals(listOf("Alpha", "Beta", "Gamma"), initial.map { it.title })
            val alpha = initial[0]
            val beta = initial[1]
            val gamma = initial[2]
            prefs.toggleStar(alpha.channelId)
            prefs.toggleStar(gamma.channelId)
            assertEquals(listOf("Alpha", "Gamma"), repo.starred().map { it.title })

            prefs.addListeningTimeMs(gamma.channelId, 90_000L)
            prefs.addListeningTimeMs(beta.channelId, 30_000L)
            prefs.addListeningTimeMs(alpha.channelId, 10_000L)
            assertEquals(90_000L, prefs.listeningTimeMs(gamma.channelId))

            prefs.mostListenedModeEnabled = true
            prefs.playMode = QueuePlayMode.MOST_LISTENED
            assertEquals(listOf("Gamma", "Beta", "Alpha"), repo.all().map { it.title })
            assertEquals(listOf("Gamma", "Alpha"), repo.starred().map { it.title })
            assertEquals(listOf("Alpha", "Beta", "Gamma"), repo.sourceStations(playlist.id).map { it.title })

            prefs.mostListenedModeEnabled = false
            assertEquals(listOf("Alpha", "Beta", "Gamma"), repo.all().map { it.title })
            assertEquals(listOf("Alpha", "Gamma"), repo.starred().map { it.title })
        } finally {
            prefs.starredIds = emptySet()
            prefs.mostListenedModeEnabled = false
        }
    }

    @Test fun historyAndCategoriesUseChannelIdentitiesAndVisibleCatalogRows() {
        val repo = fresh()
        val prefs = AppPreferences(context)
        repo.saveLocalPlaylist(
            "Stations",
            """
                #EXTM3U
                #EXTINF:-1 group-title="Jazz",Alpha
                https://radio.example/a
                #EXTINF:-1 group-title="Talk",Beta
                https://radio.example/b
                #EXTINF:-1 group-title="Jazz",Gamma
                https://radio.example/c
            """.trimIndent()
        )
        val (alpha, beta, gamma) = repo.all()
        prefs.recordVisit(alpha.channelId)
        prefs.recordVisit(beta.channelId)
        prefs.recordVisit(alpha.channelId)
        assertEquals(listOf(alpha, beta), repo.history())
        assertEquals(listOf("Jazz", "Talk"), repo.categories())
        assertEquals(listOf(alpha, gamma), repo.channelsInCategory("Jazz"))
        assertEquals(
            alpha,
            repo.findByMediaId(RadioStation.scopedMediaId(alpha.sessionItemId, "browse/library"))
        )
        repo.hideFromAll(beta)
        assertEquals(listOf("Jazz"), repo.categories())
        assertEquals(listOf(alpha, beta), repo.history())
        repo.removeFromApp(beta)
        assertEquals(listOf(alpha), repo.history())
        assertEquals(listOf(alpha.channelId), prefs.historyIds)
    }

    @Test fun refreshUpdatesAllOrderToMatchUpstreamM3uWhenNotManuallyReordered() = runBlocking {
        var body = "#EXTM3U\n" +
            "#EXTINF:-1,NOVA SANTA\nhttps://radio.example/nova-santa\n" +
            "#EXTINF:-1,Radio Nova\nhttps://radio.example/radio-nova\n" +
            "#EXTINF:-1,Rap & Hip-Hop\nhttps://radio.example/rap-hip-hop\n"
        val repo = StationCatalog(context) { body }
        val source = repo.savePlaylist("Streams", "https://radio.example/playlist.m3u")
        assertEquals(listOf("NOVA SANTA", "Radio Nova", "Rap & Hip-Hop"), repo.all().map { it.title })
        assertEquals(listOf("NOVA SANTA", "Radio Nova", "Rap & Hip-Hop"), repo.sourceStations(source.id).map { it.title })
        assertFalse(repo.hasCustomAllOrder())

        // Upstream reorders existing rows and inserts a new station.
        body = "#EXTM3U\n" +
            "#EXTINF:-1,Rap & Hip-Hop\nhttps://radio.example/rap-hip-hop\n" +
            "#EXTINF:-1,Radio Nova\nhttps://radio.example/radio-nova\n" +
            "#EXTINF:-1,FIP Rock\nhttps://radio.example/fip-rock\n" +
            "#EXTINF:-1,NOVA SANTA\nhttps://radio.example/nova-santa\n"
        repo.refreshPlaylists(force = true)

        val expected = listOf("Rap & Hip-Hop", "Radio Nova", "FIP Rock", "NOVA SANTA")
        assertEquals(expected, repo.sourceStations(source.id).map { it.title })
        assertEquals(expected, repo.all().map { it.title })
    }

    @Test fun manualAllReorderPersistsAcrossRefreshAndCanResetToSourceOrder() = runBlocking {
        var body = "#EXTM3U\n" +
            "#EXTINF:-1,Alpha\nhttps://radio.example/a\n" +
            "#EXTINF:-1,Beta\nhttps://radio.example/b\n" +
            "#EXTINF:-1,Gamma\nhttps://radio.example/c\n"
        val repo = StationCatalog(context) { body }
        val source = repo.savePlaylist("Streams", "https://radio.example/custom.m3u")
        val initial = repo.all()
        assertEquals(listOf("Alpha", "Beta", "Gamma"), initial.map { it.title })

        repo.moveStation(initial[1].channelId, -1, starredOnly = false)
        assertTrue(repo.hasCustomAllOrder())
        assertEquals(listOf("Beta", "Alpha", "Gamma"), repo.all().map { it.title })

        body = "#EXTM3U\n" +
            "#EXTINF:-1,Gamma\nhttps://radio.example/c\n" +
            "#EXTINF:-1,Alpha\nhttps://radio.example/a\n" +
            "#EXTINF:-1,Delta\nhttps://radio.example/d\n" +
            "#EXTINF:-1,Beta\nhttps://radio.example/b\n"
        repo.refreshPlaylists(force = true)
        assertEquals(listOf("Beta", "Alpha", "Gamma", "Delta"), repo.all().map { it.title })
        assertEquals(listOf("Gamma", "Alpha", "Delta", "Beta"), repo.sourceStations(source.id).map { it.title })

        repo.resetAllOrder()
        assertFalse(repo.hasCustomAllOrder())
        assertEquals(listOf("Gamma", "Alpha", "Delta", "Beta"), repo.all().map { it.title })
    }

    @Test fun staleLegacyAndMigratedOrdersAutomaticallyRestoreM3uOrderOnStartup() = runBlocking {
        val body = "#EXTM3U\n" +
            "#EXTINF:-1,First\nhttps://radio.example/1\n" +
            "#EXTINF:-1,Second\nhttps://radio.example/2\n" +
            "#EXTINF:-1,Third\nhttps://radio.example/3\n"
        val repo = StationCatalog(context) { body }
        repo.savePlaylist("Streams", "https://radio.example/order.m3u")
        val initial = repo.all()
        val prefs = AppPreferences(context)
        prefs.starredIds = setOf(initial[0].channelId, initial[2].channelId)

        // Simulate a buggy v50-54 migration that persisted a reversed all_order and presetOrder
        // without all_order_explicit / starred_order_explicit flags.
        val libPrefs = context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
        val reversedJson = org.json.JSONArray(listOf(initial[2].channelId, initial[1].channelId, initial[0].channelId)).toString()
        libPrefs.edit()
            .putString("all_order", reversedJson)
            .remove("all_order_explicit")
            .remove("starred_order_explicit")
            .putBoolean("legacy_v49_catalog_migrated", true)
            .commit()
        prefs.presetOrder = listOf(initial[2].channelId, initial[0].channelId)

        val restarted = StationCatalog(context) { body }
        assertFalse(restarted.hasCustomAllOrder())
        assertEquals(listOf("First", "Second", "Third"), restarted.all().map { it.title })
        assertEquals(listOf("First", "Third"), restarted.starred().map { it.title })
    }
}
