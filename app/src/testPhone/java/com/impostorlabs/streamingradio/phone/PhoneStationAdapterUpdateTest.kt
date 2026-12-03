package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.RecyclerView
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.ArtworkContentProvider
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import com.impostorlabs.streamingradio.playback.ProgramAnnouncement
import com.impostorlabs.streamingradio.playback.SessionMetadataComposer
import com.impostorlabs.streamingradio.playback.StationArtworkStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneStationAdapterUpdateTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var prefs: AppPreferences
    private lateinit var repo: StationCatalog
    private lateinit var artworkLoading: MutableStateFlow<Set<String>>
    private lateinit var previousArtworkLoading: Set<String>

    @Before
    fun resetState() {
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE).edit().clear()
            .putString("sources", "[]").commit()
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs = AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
        }
        repo = StationCatalog.get(context)
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        artworkLoading = stationArtworkLoadingState()
        previousArtworkLoading = artworkLoading.value
        artworkLoading.value = emptySet()
    }

    @Suppress("UNCHECKED_CAST")
    private fun stationArtworkLoadingState(): MutableStateFlow<Set<String>> {
        val field = StationArtworkStore::class.java.getDeclaredField("activeStations")
            .apply { isAccessible = true }
        return field.get(StationArtworkStore) as MutableStateFlow<Set<String>>
    }

    @After
    fun restoreState() {
        artworkLoading.value = previousArtworkLoading
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        StationCatalog.resetForTest()
    }

    @Test fun visibleFallbackStaysUntilTheRowReturnsToView() =
        withLogoRow("steady", Color.CYAN) { adapter, holder, restore ->
            adapter.onBindViewHolder(holder, 0)
            val initialFallback = holder.logo.drawable
            assertTrue(initialFallback is PhoneStationArtwork)

            restore()
            var payload: Any? = null
            adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onItemRangeChanged(start: Int, count: Int, value: Any?) {
                    if (start == 0) payload = value
                }
            })
            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("steady"))
            adapter.update(listOf(station("steady", "https://logos.example/steady.png")))
            adapter.onBindViewHolder(holder, 0, mutableListOf(requireNotNull(payload)))
            assertTrue(holder.logo.drawable === initialFallback)

            val returningHolder = org.mockito.Mockito.spy(holder)
            org.mockito.Mockito.doReturn(0).`when`(returningHolder).bindingAdapterPosition
            adapter.onViewAttachedToWindow(returningHolder)
            assertEquals(Color.CYAN, (holder.logo.drawable as BitmapDrawable).bitmap.getPixel(16, 16))
        }

    @Test fun coldRestartPersistentLogoIsReadyInTheBoundStationRow() =
        withLogoRow("cold", Color.MAGENTA) { adapter, holder, restore ->
            restore()
            adapter.onBindViewHolder(holder, 0)
            assertEquals(Color.MAGENTA, (holder.logo.drawable as BitmapDrawable).bitmap.getPixel(16, 16))
        }

    @Test fun finishingStationArtworkLoadRefreshesVisibleRowFromInitialsToLogo() =
        withLogoRow("fresh", Color.GREEN) { adapter, holder, restore ->
            adapter.onBindViewHolder(holder, 0)
            assertTrue(holder.logo.drawable is PhoneStationArtwork)

            val payloads = mutableListOf<Any?>()
            adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onItemRangeChanged(start: Int, count: Int, value: Any?) {
                    if (start == 0) payloads += value
                }
            })
            val st = station("fresh", "https://logos.example/fresh.png")
            artworkLoading.value = setOf("fresh")
            adapter.update(listOf(st))
            payloads.clear()

            restore()
            artworkLoading.value = emptySet()
            adapter.update(listOf(st))

            assertTrue("Finishing artwork load must notify row", payloads.isNotEmpty())
            adapter.onBindViewHolder(holder, 0, mutableListOf(requireNotNull(payloads.last())))
            assertEquals(Color.GREEN, (holder.logo.drawable as BitmapDrawable).bitmap.getPixel(16, 16))
        }

    @Test fun attachedVisibleRowRefreshesImmediatelyOnStationArtworkPayload() =
        withLogoRow("attached", Color.BLUE) { adapter, holder, restore ->
            adapter.onBindViewHolder(holder, 0)
            val attachedHolder = org.mockito.Mockito.spy(holder)
            org.mockito.Mockito.doReturn(0).`when`(attachedHolder).bindingAdapterPosition
            adapter.onViewAttachedToWindow(attachedHolder)
            assertTrue(attachedHolder.artworkAttached)
            assertTrue(attachedHolder.logo.drawable is PhoneStationArtwork)

            val payloads = mutableListOf<Any?>()
            adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
                override fun onItemRangeChanged(start: Int, count: Int, value: Any?) {
                    if (start == 0) payloads += value
                }
            })
            val st = station("attached", "https://logos.example/attached.png")
            artworkLoading.value = setOf("attached")
            adapter.update(listOf(st))
            payloads.clear()

            restore()
            artworkLoading.value = emptySet()
            adapter.update(listOf(st))

            assertTrue("Artwork finish must emit refresh payload", payloads.isNotEmpty())
            adapter.onBindViewHolder(attachedHolder, 0, mutableListOf(requireNotNull(payloads.last())))
            assertEquals(
                "Attached visible row must swap initials for loaded logo immediately",
                Color.BLUE,
                (attachedHolder.logo.drawable as BitmapDrawable).bitmap.getPixel(16, 16)
            )
        }

    private fun withLogoRow(
        id: String,
        color: Int,
        checkRow: (PhoneStationAdapter, PhoneStationAdapter.Holder, restore: () -> Unit) -> Unit,
    ) {
        prefs.onlineArtworkEnabled = true
        val station = station(id, "https://logos.example/$id.png")
        val metadata = SessionMetadataComposer(context, prefs)
        val expectedUri = Uri.Builder()
            .scheme("content")
            .authority(ArtworkContentProvider.providerAuthority(context))
            .appendPath("station")
            .appendPath(PlaylistM3uCodec.stableKey(station.channelId))
            .build()
        assertEquals(expectedUri, metadata.stationArtworkUri(station))
        val uri = requireNotNull(metadata.phoneStationArtworkUri(context, prefs, station))
        assertEquals(Uri.parse("https://logos.example/$id.png"), uri)

        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val cache = PhoneStationArtworkCache(context, host.get().lifecycleScope)
        val artworkFile = cache.cacheFileForTest(uri)
        try {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(color)
            }
            try {
                artworkFile.outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
            val adapter = PhoneStationAdapter(host.get(), prefs, repo, artworkCache = cache) { }
            adapter.update(listOf(station))
            val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
            checkRow(adapter, holder) { runBlocking { cache.restore(uri) } }
        } finally {
            host.pause().stop().destroy()
            artworkFile.delete()
        }
    }

    @Test fun metadataAndLogoLoadingUpdatesOnlyNotifyAffectedStationRows() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val rows = listOf(station("alpha"), station("nova"), station("charlie"))
        val changes = mutableListOf<Change>()
        var invalidatedAll = false
        val adapter = PhoneStationAdapter(host.get(), prefs, repo) { }
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() { invalidatedAll = true }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                repeat(itemCount) { changes += Change(positionStart + it, null) }
            }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                repeat(itemCount) { changes += Change(positionStart + it, payload) }
            }
        })
        try {
            adapter.update(rows)
            changes.clear()
            invalidatedAll = false

            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("nova"))
            LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(
                ProgramAnnouncement(
                    rawText = "Artist - Track",
                    performer = "Artist",
                    trackTitle = "Track"
                )
            ))
            adapter.update(rows)

            assertFalse("Playback metadata must not invalidate the full playlist", invalidatedAll)
            assertEquals("Only the active station row should update", listOf(1), changes.map { it.position })
            assertTrue("State-only updates should carry a reusable payload", changes.single().payload != null)
            assertPayloadReusesHolder(context, changes.single().payload)
            changes.clear()

            artworkLoading.value = setOf("nova")
            adapter.update(rows)

            assertFalse("Logo loading must not invalidate the full playlist", invalidatedAll)
            assertEquals("Loading Nova artwork should update only its row", listOf(1), changes.map { it.position })
            assertTrue("Logo updates should carry a reusable payload", changes.single().payload != null)
            assertPayloadReusesHolder(context, changes.single().payload)
            changes.clear()

            artworkLoading.value = emptySet()
            adapter.update(rows)

            assertEquals("Finishing Nova artwork should update only its row", listOf(1), changes.map { it.position })
            assertTrue(changes.single().payload != null)
            assertPayloadReusesHolder(context, changes.single().payload)
            changes.clear()

            LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected("charlie"))
            adapter.update(rows)

            assertFalse("Station changes must keep the existing list", invalidatedAll)
            assertEquals("Refresh both the former and current station", listOf(1, 2), changes.map { it.position })
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun phoneStationArtworkUriFallsBackToHttpsPlaylistLogoUntilHighResStoreImageExists() {
        prefs.onlineArtworkEnabled = true
        val metadata = SessionMetadataComposer(context, prefs)
        val withHttpsLogo = station("pl-https", "https://logos.example/station.png")
        val withNonNetworkLogo = station("pl-file", "file:///data/user/0/app/private.png")
        val storeUri = metadata.stationArtworkUri(withHttpsLogo)

        // Without a validated >=512px store logo, Phone must display the playlist's HTTPS tvg-logo.
        assertEquals(
            Uri.parse("https://logos.example/station.png"),
            metadata.phoneStationArtworkUri(context, prefs, withHttpsLogo)
        )
        // Non-network links are never trusted; fall back to the content provider route.
        assertEquals(
            metadata.stationArtworkUri(withNonNetworkLogo),
            metadata.phoneStationArtworkUri(context, prefs, withNonNetworkLogo)
        )

        // Offline mode must not return remote artwork URLs.
        prefs.onlineArtworkEnabled = false
        assertEquals(storeUri, metadata.phoneStationArtworkUri(context, prefs, withHttpsLogo))
        prefs.onlineArtworkEnabled = true

        // Once a >=512px store logo exists, Phone switches to the validated local store URI.
        val stationDir = java.io.File(context.filesDir, "station-art").apply { mkdirs() }
        val highRes = java.io.File(stationDir, "${PlaylistM3uCodec.stableKey(withHttpsLogo.channelId)}.jpg")
        val bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        try {
            highRes.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            assertEquals(storeUri, metadata.phoneStationArtworkUri(context, prefs, withHttpsLogo))
        } finally {
            bmp.recycle()
            highRes.delete()
        }
    }

    @Test fun unchangedCachedStationThumbnailsDoNotEmitPhantomOnLoadedCallbacks() {
        prefs.onlineArtworkEnabled = true
        val station = station("no-blink")
        val metadata = SessionMetadataComposer(context, prefs)
        val uri = requireNotNull(metadata.phoneStationArtworkUri(context, prefs, station))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val cache = PhoneStationArtworkCache(context, host.get().lifecycleScope)
        val artworkFile = cache.cacheFileForTest(uri)
        try {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.YELLOW)
            }
            try {
                artworkFile.outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
            runBlocking { cache.restore(uri) }
            val loadedUris = mutableListOf<Uri>()
            cache.onLoaded = { loadedUris += it }

            // Prefetching an already-cached mutable URI must not reload or emit onLoaded.
            cache.prefetch(listOf(uri))
            org.robolectric.shadows.ShadowLooper.shadowMainLooper().idle()
            assertTrue("Prefetching an unchanged cached station must not emit onLoaded", loadedUris.isEmpty())

            // Even an explicit ensureLoaded revalidation with unchanged source bytes must not fire onLoaded.
            cache.ensureLoaded(uri)
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline) {
                org.robolectric.shadows.ShadowLooper.shadowMainLooper().idle()
                Thread.sleep(10)
            }
            assertTrue("Unchanged mutable bytes must not emit phantom onLoaded notifications", loadedUris.isEmpty())
        } finally {
            host.pause().stop().destroy()
            artworkFile.delete()
        }
    }

    @Test fun sharedRemoteLogoUrlMarksFallbackAmbiguousInsteadOfOverwriting() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val cache = PhoneStationArtworkCache(context, host.get().lifecycleScope)
        try {
            val sharedUrl = Uri.parse("https://logos.example/shared-dead.png")
            val uniqueUrl = Uri.parse("https://logos.example/unique-dead.png")
            val fbA = Uri.parse("content://test/station/a")
            val fbB = Uri.parse("content://test/station/b")

            cache.registerFallback(uniqueUrl, fbA)
            cache.registerFallback(uniqueUrl, fbA)
            assertEquals(fbA, cache.fallbackForTest(uniqueUrl))

            cache.registerFallback(sharedUrl, fbA)
            assertEquals(fbA, cache.fallbackForTest(sharedUrl))
            cache.registerFallback(sharedUrl, fbB)
            assertEquals(
                "Shared broken URL across distinct stations must not render another station's fallback",
                null,
                cache.fallbackForTest(sharedUrl)
            )
            // Re-registering station A must keep it ambiguous.
            cache.registerFallback(sharedUrl, fbA)
            assertEquals(null, cache.fallbackForTest(sharedUrl))
        } finally {
            host.pause().stop().destroy()
        }
    }

    private fun station(id: String, artworkLink: String? = null) = RadioStation(
        channelId = id,
        title = id.replaceFirstChar { it.uppercase() },
        category = "Radio",
        streamUri = "https://radio.example/$id",
        artworkLink = artworkLink
    )

    private data class Change(val position: Int, val payload: Any?)

    private fun assertPayloadReusesHolder(context: Context, payload: Any?) {
        val holder = object : RecyclerView.ViewHolder(View(context)) { }
        assertTrue(
            "RecyclerView should reuse holders for adapter state payloads",
            DefaultItemAnimator().canReuseUpdatedViewHolder(holder, listOf(requireNotNull(payload)))
        )
    }
}
