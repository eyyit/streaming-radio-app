package com.impostorlabs.streamingradio.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper.shadowMainLooper

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StationIdentityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetSharedState() {
        StationCatalog.resetForTest()
        shadowMainLooper().idle()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @After
    fun releaseSharedState() {
        StationCatalog.resetForTest()
        shadowMainLooper().idle()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    private fun station() = RadioStation(
        channelId = "harbor-7",
        title = "Harbor Radio",
        category = "Ambient",
        streamUri = "https://radio.example/live"
    )

    @Test fun plainMediaIdRoundTripsChannelIdentity() {
        val station = station()
        assertEquals("ch:harbor-7", station.sessionItemId)
        assertEquals(station.channelId, RadioStation.parseChannelId(station.sessionItemId))
        assertNull(RadioStation.extractScopeParent(station.sessionItemId))
        assertEquals(CatalogSourceKind.EMBEDDED, station.sourceKind)
    }

    @Test fun invalidPrefixesAndEmptyIdentifiersAreRejected() {
        listOf<String?>(
            null, "", "harbor-7", "CH:harbor-7", "station:harbor-7",
            " ch:harbor-7", "ch:", "ch: \t", "ch:?ctx=library", "ch:#art=revision"
        ).forEach { mediaId ->
            assertNull(mediaId, RadioStation.parseChannelId(mediaId))
        }
    }

    @Test fun scopedIdEncodesReservedCharactersAndSpaces() {
        val parent = "library/Evening Mix + Favorites?x=1&y=2"
        val mediaId = RadioStation.scopedMediaId(station().sessionItemId, parent)
        assertEquals(
            "ch:harbor-7?ctx=library%2FEvening+Mix+%2B+Favorites%3Fx%3D1%26y%3D2",
            mediaId
        )
        assertEquals(parent, RadioStation.extractScopeParent(mediaId))
        assertEquals("harbor-7", RadioStation.parseChannelId(mediaId))
    }

    @Test fun unicodeScopesAndEmbeddedTagTextRoundTrip() {
        listOf(
            "library/東京/夜 🎵",
            "collections/Café/Été",
            "groups/موسيقى",
            "library/a?ctx=b#art=c",
            "library/100% + favorites"
        ).forEach { parent ->
            val scoped = RadioStation.scopedMediaId(station().sessionItemId, parent)
            val decorated = RadioStation.artworkTaggedMediaId(scoped, "revision")
            assertEquals(parent, RadioStation.extractScopeParent(scoped))
            assertEquals(parent, RadioStation.extractScopeParent(decorated))
            assertEquals("harbor-7", RadioStation.parseChannelId(decorated))
        }
    }

    @Test fun replacingScopeDropsPreviousQueryAndArtworkFragment() {
        val decorated = RadioStation.artworkTaggedMediaId(
            RadioStation.scopedMediaId(station().sessionItemId, "library/old"),
            "revision"
        )
        val replacement = RadioStation.scopedMediaId(decorated, "library/new")
        assertEquals("ch:harbor-7?ctx=library%2Fnew", replacement)
        assertFalse(replacement.contains("#"))
        assertEquals("library/new", RadioStation.extractScopeParent(replacement))
        assertEquals("harbor-7", RadioStation.parseChannelId(replacement))
        assertEquals(replacement, RadioStation.scopedMediaId(replacement, "library/new"))
    }

    @Test fun blankScopesAreEncodedButExtractAsAbsent() {
        listOf("", " ", "\t\n").forEach { parent ->
            val result = RadioStation.scopedMediaId(station().sessionItemId, parent)
            assertTrue(result.startsWith("ch:harbor-7?ctx="))
            assertNull(RadioStation.extractScopeParent(result))
            assertEquals("harbor-7", RadioStation.parseChannelId(result))
        }
    }

    @Test fun malformedOrBlankScopeValuesDoNotLoseChannelIdentity() {
        listOf("", "+", "%20%09", "%", "%2", "%GG").forEach { value ->
            val mediaId = "ch:harbor-7?ctx=$value"
            assertNull(value, RadioStation.extractScopeParent(mediaId))
            assertEquals("harbor-7", RadioStation.parseChannelId(mediaId))
            assertNull(RadioStation.extractScopeParent("$mediaId#art=revision"))
        }
    }

    @Test fun scopeExtractionUsesQueryParametersAndIgnoresFragments() {
        assertEquals(
            "library/new",
            RadioStation.extractScopeParent(
                "ch:harbor-7?other=value&%63tx=library%2Fnew#art=revision"
            )
        )
        assertNull(RadioStation.extractScopeParent("ch:harbor-7#art=revision?ctx=ignored"))
        assertNull(RadioStation.extractScopeParent("ch:harbor-7?other=value"))
        assertNull(RadioStation.extractScopeParent(null))
    }

    @Test fun artworkTagUsesTheSuppliedDigestAndPreservesScope() {
        val scoped = RadioStation.scopedMediaId(station().sessionItemId, "library/starred")
        val digest = PlaylistM3uCodec.stableKey("https://images.example/cover.png")
        val decorated = RadioStation.artworkTaggedMediaId(scoped, digest)
        assertEquals("$scoped#art=$digest", decorated)
        assertEquals("library/starred", RadioStation.extractScopeParent(decorated))
        assertEquals("harbor-7", RadioStation.parseChannelId(decorated))
    }

    @Test fun artworkReplacementIsStableAndDoesNotAccumulateFragments() {
        val scoped = RadioStation.scopedMediaId(station().sessionItemId, "library/starred")
        val first = RadioStation.artworkTaggedMediaId(scoped, "first")
        val second = RadioStation.artworkTaggedMediaId(first, "second")
        assertEquals(first, RadioStation.artworkTaggedMediaId(first, "first"))
        assertEquals("$scoped#art=second", second)
        assertNotEquals(first, second)
        assertEquals("library/starred", RadioStation.extractScopeParent(second))
        assertEquals("harbor-7", RadioStation.parseChannelId(second))
    }

    @Test fun absentFeedsFallBackToThePrimaryStream() {
        assertEquals(
            listOf(
                AudioFeed(
                    endpointUrl = "https://radio.example/live",
                    bitrateKbps = 0,
                    descriptor = ""
                )
            ),
            station().availableFeeds()
        )
    }

    @Test fun explicitFeedsPreserveOrderDescriptorsAndBitrates() {
        val feeds = listOf(
            AudioFeed(
                endpointUrl = "https://radio.example/high",
                bitrateKbps = 320,
                descriptor = "High quality"
            ),
            AudioFeed(
                endpointUrl = "https://radio.example/low",
                bitrateKbps = 64,
                descriptor = "Low bandwidth"
            )
        )
        assertEquals(feeds, station().copy(alternateFeeds = feeds).availableFeeds())
        assertEquals(2, station().copy(alternateFeeds = feeds).availableFeeds().size)
    }

    @Test
    fun readersKeepTheCommittedSnapshotWhileDiskPersistenceIsBlocked() = runBlocking {
        val storage = controlledStorage()
        val wrapped = catalogContext(storage)
        var body = playlistBody("Before", "https://radio.example/live")
        val catalog = StationCatalog(wrapped) { body }
        val source = catalog.savePlaylist("Saved", "https://radio.example/catalog.m3u")
        val original = catalog.all()
        val oldStation = original.single()
        val preferences = AppPreferences(wrapped)
        preferences.starredIds = setOf(oldStation.channelId)
        preferences.historyIds = listOf(oldStation.channelId)
        settlePreferenceChanges(catalog)
        val revision = catalog.revisions.value
        val enteredCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        storage.beforeCommit = {
            enteredCommit.countDown()
            check(releaseCommit.await(10, TimeUnit.SECONDS)) {
                "Test did not release the blocked commit"
            }
        }
        body = playlistBody("After", oldStation.streamUri)

        try {
            val writer = executor.submit<PlaylistSource> {
                runBlocking {
                    catalog.savePlaylist("Updated", source.url, source.id)
                }
            }
            assertTrue(enteredCommit.await(10, TimeUnit.SECONDS))

            val reader = executor.submit<Boolean> {
                assertEquals(original, catalog.all())
                assertEquals(original, catalog.starred())
                assertEquals(original, catalog.history())
                assertEquals(original, catalog.sourceStations(source.id))
                assertEquals(oldStation, catalog.findByMediaId(oldStation.sessionItemId))
                assertEquals(listOf(source), catalog.playlists())
                assertEquals(revision, catalog.revisions.value)
                true
            }
            assertTrue(reader.get(5, TimeUnit.SECONDS))
            assertFalse(writer.isDone)

            releaseCommit.countDown()
            assertEquals(source.id, writer.get(10, TimeUnit.SECONDS).id)
            assertEquals("After", catalog.all().single().title)
            assertEquals(oldStation.channelId, catalog.all().single().channelId)
            assertEquals("Before", original.single().title)
            assertTrue(catalog.revisions.value > revision)
        } finally {
            storage.beforeCommit = null
            releaseCommit.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun failedMetadataCommitRollsBackCacheIdentityAndPublication() = runBlocking {
        val storage = controlledStorage()
        val wrapped = catalogContext(storage)
        val originalBody = playlistBody("Café 東京", "https://radio.example/original")
        var body = originalBody
        val catalog = StationCatalog(wrapped) { body }
        val source = catalog.savePlaylist("Original", "https://radio.example/catalog.m3u")
        settlePreferenceChanges(catalog)
        val original = catalog.all()
        val metadata = storage.all.toMap()
        val revision = catalog.revisions.value

        body = playlistBody("Rejected", "https://radio.example/rejected")
        storage.failNextCommit.set(true)
        val failure = runCatching {
            catalog.savePlaylist("Rejected", source.url, source.id)
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(original, catalog.all())
        assertEquals(listOf(source), catalog.playlists())
        assertEquals(original.single(), catalog.findByMediaId(original.single().sessionItemId))
        assertEquals(revision, catalog.revisions.value)
        assertEquals(metadata, storage.all)
        assertEquals(originalBody, cacheFile(source).readText(Charsets.UTF_8))

        val restarted = StationCatalog(wrapped) {
            error("Startup must not fetch a remote playlist")
        }
        assertEquals(original, restarted.all())
        assertEquals(listOf(source), restarted.playlists())

        val accepted = catalog.savePlaylist("Accepted", source.url, source.id)
        assertEquals(source.id, accepted.id)
        assertEquals("Rejected", catalog.all().single().title)
        assertNotEquals(original.single().channelId, catalog.all().single().channelId)
    }

    @Test
    fun startupHydrationDoesNotRewriteUnchangedMetadata() {
        val storage = controlledStorage()
        val wrapped = catalogContext(storage)
        val catalog = StationCatalog(wrapped) {
            error("Unexpected fetch")
        }
        assertEquals(0, storage.commits.get())

        val source = catalog.saveLocalPlaylist(
            "Saved",
            playlistBody("Café 東京", "https://radio.example/live")
        )
        val original = catalog.all()
        val afterSave = storage.commits.get()
        assertTrue(afterSave > 0)

        val restarted = StationCatalog(wrapped) {
            error("Unexpected fetch")
        }
        assertEquals(original, restarted.all())
        assertEquals(listOf(source), restarted.playlists())
        assertEquals(afterSave, storage.commits.get())

        assertTrue(restarted.removePlaylist(source.id))
        val afterRemoval = storage.commits.get()
        val detachedRestart = StationCatalog(wrapped) {
            error("Unexpected fetch")
        }
        assertTrue(detachedRestart.all().isEmpty())
        assertEquals(original.single(), detachedRestart.findById(original.single().channelId))
        assertEquals(afterRemoval, storage.commits.get())
    }

    @Test
    fun corruptUtf8CacheKeepsLiveRowsAndIsRejectedDuringColdHydration() {
        val catalog = StationCatalog(context) {
            error("Unexpected fetch")
        }
        val source = catalog.saveLocalPlaylist(
            "Unicode",
            playlistBody("Café 東京 \uD83D\uDE80", "https://radio.example/live")
        )
        val original = catalog.all()
        val corrupt = "#EXTM3U\n#EXTINF:-1,".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xc3.toByte(), 0x28) +
            "\nhttps://radio.example/rejected\n".toByteArray(Charsets.UTF_8)
        cacheFile(source).writeBytes(corrupt)

        catalog.reloadPlaylistCache(listOf(source))
        assertEquals(original, catalog.all())
        assertEquals(original, catalog.sourceStations(source.id))
        assertEquals("Café 東京 \uD83D\uDE80", catalog.all().single().title)

        val restarted = StationCatalog(context) {
            error("Unexpected fetch")
        }
        assertTrue(restarted.all().isEmpty())
        assertTrue(restarted.sourceStations(source.id).isEmpty())
        assertArrayEquals(corrupt, cacheFile(source).readBytes())
    }

    @Test
    fun retainedIdentitiesAreBoundedWithoutEvictingProtectedStations() = runBlocking {
        val storage = controlledStorage()
        val wrapped = catalogContext(storage)
        val batchSize = CatalogLimits.MAX_STATIONS_PER_SOURCE
        var body = playlistRows(0, batchSize)
        val catalog = StationCatalog(wrapped) { body }
        val source = catalog.savePlaylist("Rotating", "https://radio.example/rotating.m3u")
        val initial = catalog.all()
        val favorite = initial[0]
        val active = initial[1]
        val recent = initial.drop(2).take(AppPreferences.MAX_HISTORY)
        val removed = initial[2 + AppPreferences.MAX_HISTORY]
        val preferences = AppPreferences(wrapped)

        preferences.starredIds = setOf(favorite.channelId)
        preferences.historyIds = recent.map { it.channelId }
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(active.channelId))
        catalog.removeFromApp(removed)

        val batches = CatalogLimits.MAX_RETAINED_IDENTITIES / batchSize + 2
        for (batch in 1 until batches) {
            body = playlistRows(batch * batchSize, batchSize)
            catalog.savePlaylist("Rotating", source.url, source.id)
        }

        val identities = JSONObject(storage.getString("channel_ids", "{}")!!)
        val protectedDetachedCount = AppPreferences.MAX_HISTORY + 3
        assertTrue(
            identities.length() <=
                CatalogLimits.MAX_RETAINED_IDENTITIES + batchSize + protectedDetachedCount
        )
        assertEquals(favorite.channelId, identities.getString(favorite.streamUri))
        assertEquals(active.channelId, identities.getString(active.streamUri))
        assertEquals(removed.channelId, identities.getString(removed.streamUri))
        for (station in recent) {
            assertEquals(station.channelId, identities.getString(station.streamUri))
        }
        assertFalse(identities.has(initial[100].streamUri))
        assertNull(catalog.findById(initial[100].channelId))
        assertEquals(listOf(favorite), catalog.starred())
        assertEquals(recent, catalog.history())
        assertEquals(active, catalog.findById(active.channelId))
        assertNull(catalog.findById(removed.channelId))
        assertEquals(removed.channelId, catalog.restorableStations().single().station.channelId)

        val retained = JSONArray(storage.getString("retained_snapshots", "[]")!!)
        assertTrue(
            retained.length() <=
                CatalogLimits.MAX_RETAINED_IDENTITIES + protectedDetachedCount
        )

        val restarted = StationCatalog(wrapped) {
            error("Unexpected fetch")
        }
        assertEquals(listOf(favorite), restarted.starred())
        assertEquals(recent, restarted.history())
        assertEquals(active, restarted.findById(active.channelId))
        assertEquals(
            removed.channelId,
            restarted.restorableStations().single().station.channelId
        )
    }

    @Test
    fun singletonAndAsyncImportsRemainSynchronousAtCompletion() = runBlocking {
        val catalog = StationCatalog.get(context)
        assertSame(catalog, StationCatalog.get(context))
        val source = catalog.saveLocalPlaylistAsync(
            "Imported",
            playlistBody("Harbor", "https://radio.example/live")
        )
        val station = catalog.sourceStations(source.id).single()
        assertEquals(station, catalog.findByMediaId(station.sessionItemId))
        assertEquals(listOf(source), catalog.playlists())

        StationCatalog.resetForTest()
        assertTrue(catalog.observationStoppedForTest)
        val restarted = StationCatalog.get(context)
        assertNotSame(catalog, restarted)
        assertEquals(listOf(source), restarted.playlists())
        assertEquals(station, restarted.sourceStations(source.id).single())
    }

    @Test
    fun resetClosesDirectCatalogsAndPreventsLaterPreferencePublication() = runBlocking {
        val first = StationCatalog(context) {
            error("Unexpected fetch")
        }
        val second = StationCatalog(context) {
            error("Unexpected fetch")
        }
        val shared = StationCatalog.get(context)
        val preferences = AppPreferences(context)

        preferences.historyIds = listOf("before-reset")
        shadowMainLooper().idle()

        StationCatalog.resetForTest()

        val catalogs = listOf(first, second, shared)
        catalogs.forEach {
            assertTrue(it.observationStoppedForTest)
        }
        val stoppedRevisions = catalogs.map { it.revisions.value }

        preferences.historyIds = listOf("after-reset")
        preferences.starredIds = setOf("after-reset")
        shadowMainLooper().idle()

        assertEquals(stoppedRevisions, catalogs.map { it.revisions.value })

        // Both explicit close and reset remain safe after resources were released.
        catalogs.forEach { it.close() }
        StationCatalog.resetForTest()

        val replacement = StationCatalog.get(context)
        assertNotSame(shared, replacement)
        assertFalse(replacement.observationStoppedForTest)
        val revision = replacement.revisions.value
        preferences.historyIds = listOf("replacement")
        settlePreferenceChanges(replacement)
        assertTrue(replacement.revisions.value > revision)
    }

    @Test
    fun rotatingSessionQueryTokenPreservesChannelIdsFavoritesAndBijectionAcrossRestarts() = runBlocking {
        var token = "aaaa1111bbbb2222"
        val catalog = StationCatalog(context) {
            """
                #EXTM3U
                #EXTINF:-1,Station One
                https://radio.example/one?s=$token
                #EXTINF:-1,Station Two
                https://radio.example/two?s=$token
                #EXTINF:-1,Station Three
                https://radio.example/three?s=$token
            """.trimIndent()
        }
        val source = catalog.savePlaylist("Live", "https://radio.example/playlist.m3u")
        val initial = catalog.all()
        assertEquals(3, initial.size)

        val prefs = AppPreferences(context)
        prefs.starredIds = setOf(initial[1].channelId)
        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(initial[0].channelId))
        settlePreferenceChanges(catalog)

        // Simulate a 5-minute refresh where the server returns a rotated ?s= token on every URL.
        token = "cccc3333dddd4444"
        val refreshedCount = catalog.refreshPlaylists(force = true)
        assertEquals(1, refreshedCount)

        val afterRefresh = catalog.all()
        assertEquals(initial.map { it.channelId }, afterRefresh.map { it.channelId })
        assertEquals(
            listOf(
                "https://radio.example/one?s=cccc3333dddd4444",
                "https://radio.example/two?s=cccc3333dddd4444",
                "https://radio.example/three?s=cccc3333dddd4444"
            ),
            afterRefresh.map { it.streamUri }
        )
        assertEquals(listOf(afterRefresh[1]), catalog.starred())
        assertFalse(catalog.isDetachedStarred(initial[1].channelId))

        // Restarting the catalog must preserve every identity 1-to-1.
        StationCatalog.resetForTest()
        val restarted = StationCatalog(context) { error("Unexpected fetch") }
        assertEquals(initial.map { it.channelId }, restarted.all().map { it.channelId })
        assertEquals(listOf(afterRefresh[1]), restarted.starred())
    }

    @Test
    fun distinctQueryDisambiguatedStreamsOnSameBasePathNeverCollide() = runBlocking {
        var body = """
            #EXTM3U
            #EXTINF:-1,Channel 1
            https://radio.example/live?channel=1
            #EXTINF:-1,Channel 2
            https://radio.example/live?channel=2
        """.trimIndent()
        val catalog = StationCatalog(context) { body }
        catalog.savePlaylist("Multi", "https://radio.example/multi.m3u")
        val initial = catalog.all()
        assertEquals(2, initial.size)
        assertNotEquals(initial[0].channelId, initial[1].channelId)

        body = """
            #EXTM3U
            #EXTINF:-1,Channel 1
            https://radio.example/live?channel=1
            #EXTINF:-1,Channel 3
            https://radio.example/live?channel=3
        """.trimIndent()
        catalog.refreshPlaylists(force = true)
        val updated = catalog.all()
        assertEquals(initial[0].channelId, updated[0].channelId)
        assertNotEquals(initial[1].channelId, updated[1].channelId)
        assertNotEquals(updated[0].channelId, updated[1].channelId)
    }

    private suspend fun settlePreferenceChanges(catalog: StationCatalog) {
        // SharedPreferences may post callbacks to Main, and the catalog then
        // submits each observer transaction to its own serial worker.
        shadowMainLooper().idle()
        catalog.awaitPreferenceChangesForTest()
    }

    private fun playlistBody(title: String, address: String): String =
        "#EXTM3U\n#EXTINF:-1,$title\n$address\n"

    private fun playlistRows(start: Int, count: Int): String =
        "#EXTM3U\n" + (start until start + count).joinToString("\n") {
            "#EXTINF:-1,Station $it\nhttps://radio.example/stream/$it"
        }

    private fun cacheFile(source: PlaylistSource): File =
        File(
            File(context.filesDir, "playlists"),
            "${PlaylistM3uCodec.stableKey(source.url)}.m3u"
        )

    private fun controlledStorage(): ControlledPreferences =
        ControlledPreferences(
            context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
        )

    private fun catalogContext(storage: SharedPreferences): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "playlist_library") storage
                else super.getSharedPreferences(name, mode)
        }

    private class ControlledPreferences(
        private val delegate: SharedPreferences
    ) : SharedPreferences by delegate {
        val commits = AtomicInteger()
        val failNextCommit = AtomicBoolean()

        @Volatile
        var beforeCommit: (() -> Unit)? = null

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    commits.incrementAndGet()
                    val action = beforeCommit
                    beforeCommit = null
                    action?.invoke()
                    val fail = failNextCommit.getAndSet(false)
                    val committed = editor.commit()
                    // Model a failure after SharedPreferences has changed its
                    // in-memory map, requiring explicit metadata rollback.
                    return committed && !fail
                }
            }
        }
    }
}
