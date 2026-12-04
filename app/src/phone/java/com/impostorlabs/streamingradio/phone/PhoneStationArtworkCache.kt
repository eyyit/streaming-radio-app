package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import androidx.lifecycle.LifecycleCoroutineScope
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.playback.ArtworkAccessPolicy
import com.impostorlabs.streamingradio.playback.ArtworkContentProvider
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import com.impostorlabs.streamingradio.ui.FramedArtworkDrawable
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Supplies row artwork from a bounded memory cache and persistent thumbnails. */
internal class PhoneStationArtworkCache(
    context: Context,
    private val scope: LifecycleCoroutineScope
) {
    private data class Thumbnail(
        val bitmap: Bitmap,
        val sourceKey: String,
        val policyKey: String
    )

    private val cacheContext = context.applicationContext
    private val artworkPreferences = AppPreferences(cacheContext)
    private val stationArtworkPreferences = cacheContext.getSharedPreferences(
        "station_artwork_checks",
        Context.MODE_PRIVATE
    )
    private val providerAuthority = ArtworkContentProvider.providerAuthority(cacheContext)
    private val thumbnailDirectory =
        File(canonicalBase(cacheContext.cacheDir), "phone-station-artwork").apply { mkdirs() }

    private fun canonicalBase(directory: File): File =
        runCatching { directory.canonicalFile }.getOrDefault(directory.absoluteFile)

    private val rowThumbnails =
        object : LruCache<String, Thumbnail>(THUMBNAIL_MEMORY_BYTES) {
            override fun sizeOf(key: String, value: Thumbnail) =
                value.bitmap.allocationByteCount
        }

    private val activeThumbnailLoads = mutableMapOf<String, Uri>()
    private val forceRevalidateKeys = mutableSetOf<String>()
    private val fallbackUris = java.util.concurrent.ConcurrentHashMap<String, Uri>()
    private var pendingThumbnailUris = emptyList<Uri>()

    /**
     * Registers a local station-artwork fallback URI when a remote playlist logo URL fails (e.g. 404).
     * If multiple stations share the same broken remote URL, marks it ambiguous so each row renders
     * its own initials instead of another station's card.
     */
    fun registerFallback(primary: Uri, fallback: Uri?) {
        if (fallback == null || fallback == Uri.EMPTY || !usesNetworkArtwork(primary) || primary == fallback) return
        val key = primary.toString()
        if (fallbackUris.size >= MAX_FALLBACK_URIS && !fallbackUris.containsKey(key)) return
        val existing = fallbackUris.putIfAbsent(key, fallback)
        if (existing != null && existing != fallback && existing != Uri.EMPTY) {
            fallbackUris[key] = Uri.EMPTY
        }
    }

    internal fun fallbackForTest(primary: Uri): Uri? =
        fallbackUris[primary.toString()]?.takeIf { it != Uri.EMPTY }

    private val permitsNetworkArtwork: Boolean
        get() = artworkPreferences.onlineArtworkEnabled

    private val readableArtworkByteLimit: Long
        get() = ArtworkAccessPolicy.MAX_BYTES.toLong()

    var onLoaded: ((Uri) -> Unit)? = null

    /** Binding reads memory only; worker requests validate mutable source files. */
    fun drawable(uri: Uri?, name: String): Drawable {
        if (uri == null || !permitsThumbnail(uri)) return PhoneStationArtwork(name)
        val thumbnail = rowThumbnails.get(uri.toString())
            ?.takeIf { it.policyKey == policyKey(uri) && !it.bitmap.isRecycled }
            ?: return PhoneStationArtwork(name)
        return FramedArtworkDrawable(cacheContext.resources, thumbnail.bitmap)
    }

    /** Reuses a disk thumbnail or an already available source before displaying a row. */
    suspend fun restore(uri: Uri?) {
        if (uri == null || !permitsThumbnail(uri)) return
        val restored = withContext(ArtworkWorkScheduler.dispatcher) {
            loadThumbnail(uri, allowNetwork = false)
        } ?: return

        currentCoroutineContext().ensureActive()
        if (permitsThumbnail(uri) && restored.policyKey == policyKey(uri)) {
            rowThumbnails.put(uri.toString(), restored)
        }
    }

    /** Replaces queued work with the distinct, permitted URIs near the viewport. */
    fun prefetch(window: List<Uri>) {
        pendingThumbnailUris = window.distinct().filter(::permitsThumbnail)
        drainThumbnailQueue()
    }

    /** Revalidates mutable artwork without duplicating an active request. */
    fun ensureLoaded(uri: Uri?) {
        if (uri == null || !permitsThumbnail(uri)) return
        if (!isMutableProviderSource(uri) && rememberedThumbnail(uri) != null) return
        if (isMutableProviderSource(uri)) {
            forceRevalidateKeys.add(uri.toString())
        }

        pendingThumbnailUris = listOf(uri) + pendingThumbnailUris.filterNot { it == uri }
        drainThumbnailQueue()
    }

    suspend fun waitForInitialRemoteArt(window: List<Uri>) {
        val initialNetworkUris = window.filter {
            usesNetworkArtwork(it) && rememberedThumbnail(it) == null
        }.take(INITIAL_NETWORK_THUMBNAILS)

        prefetch(initialNetworkUris)
        withTimeoutOrNull(INITIAL_THUMBNAIL_WAIT_MS) {
            while (initialNetworkUris.any { candidate ->
                val cacheKey = candidate.toString()
                rememberedThumbnail(candidate) == null &&
                    (candidate in pendingThumbnailUris || cacheKey in activeThumbnailLoads)
            }) {
                delay(THUMBNAIL_POLL_MS)
            }
        }
    }

    private fun rememberedThumbnail(uri: Uri): Thumbnail? =
        rowThumbnails.get(uri.toString())?.takeIf {
            !it.bitmap.isRecycled && it.policyKey == policyKey(uri)
        }

    private fun drainThumbnailQueue() {
        while (activeThumbnailLoads.size < CONCURRENT_THUMBNAIL_LOADS) {
            val activeNetworkCount = activeThumbnailLoads.values.count(::usesNetworkArtwork)
            val nextUri = pendingThumbnailUris.firstOrNull { candidate ->
                val cacheKey = candidate.toString()
                cacheKey !in activeThumbnailLoads &&
                    permitsThumbnail(candidate) &&
                    (cacheKey in forceRevalidateKeys ||
                        rememberedThumbnail(candidate) == null) &&
                    (!usesNetworkArtwork(candidate) || activeNetworkCount < MAX_CONCURRENT_NETWORK_LOADS)
            } ?: return

            val cacheKey = nextUri.toString()
            pendingThumbnailUris = pendingThumbnailUris.filterNot { it == nextUri }
            forceRevalidateKeys.remove(cacheKey)
            activeThumbnailLoads[cacheKey] = nextUri
            val loadContext = if (usesNetworkArtwork(nextUri)) {
                ArtworkWorkScheduler.networkContext
            } else {
                ArtworkWorkScheduler.dispatcher
            }

            scope.launch {
                try {
                    val readyThumbnail = withContext(loadContext) {
                        loadThumbnail(nextUri, allowNetwork = true)
                    }
                    currentCoroutineContext().ensureActive()
                    if (readyThumbnail != null &&
                        permitsThumbnail(nextUri) &&
                        readyThumbnail.policyKey == policyKey(nextUri)
                    ) {
                        val previous = rowThumbnails.get(cacheKey)
                        rowThumbnails.put(cacheKey, readyThumbnail)
                        val changed = previous == null ||
                            previous.sourceKey != readyThumbnail.sourceKey ||
                            previous.policyKey != readyThumbnail.policyKey ||
                            previous.bitmap !== readyThumbnail.bitmap
                        if (changed) {
                            onLoaded?.invoke(nextUri)
                        }
                    }
                } finally {
                    activeThumbnailLoads.remove(cacheKey)
                    if (isActive) drainThumbnailQueue()
                }
            }
        }
    }

    private fun usesNetworkArtwork(uri: Uri): Boolean =
        uri.scheme.equals("http", ignoreCase = true) ||
            uri.scheme.equals("https", ignoreCase = true)

    private fun permitsThumbnail(uri: Uri): Boolean = when {
        usesNetworkArtwork(uri) -> permitsNetworkArtwork
        uri.scheme == "file" -> true
        uri.scheme == "content" -> {
            val downloadedTrack = uri.authority == providerAuthority &&
                uri.pathSegments.firstOrNull() == "track"
            !downloadedTrack || permitsNetworkArtwork
        }
        else -> false
    }

    private fun providerAddress(uri: Uri): ArtworkAccessPolicy.Address? =
        if (uri.scheme == "content" && uri.authority == providerAuthority) {
            ArtworkAccessPolicy.parseAddress(uri.toString(), providerAuthority)
        } else {
            null
        }

    private fun isMutableProviderSource(uri: Uri): Boolean =
        when (providerAddress(uri)?.kind) {
            ArtworkAccessPolicy.RouteKind.STATION,
            ArtworkAccessPolicy.RouteKind.CUSTOM -> true
            else -> false
        }

    /** Preferences are already held in memory; this does not inspect image files. */
    private fun policyKey(uri: Uri): String {
        val address = providerAddress(uri)
        val generic = if (address?.usesStationLookup == true) {
            stationArtworkPreferences.getBoolean("generic-${address.name}", false)
        } else {
            false
        }
        return "${permitsNetworkArtwork}:$generic"
    }

    /**
     * Stable provider URIs resolve mutable files. Bind disk entries to the actual
     * source bytes and policy, including replacements with unchanged size/mtime.
     * This runs on the artwork worker, except through the explicit test helper.
     */
    private fun thumbnailKey(uri: Uri, policy: String): String {
        val address = providerAddress(uri)
        if (address == null || !isMutableProviderSource(uri)) return uri.toString()

        val directory = File(canonicalBase(cacheContext.filesDir), address.kind.directoryName)
        val names = if (address.usesStationLookup) {
            listOf("${address.name}.jpg", "${address.name}-sample.jpg")
        } else {
            listOf(address.name)
        }
        val sources = names.joinToString(":") { name ->
            sourceDigest(File(directory, name), directory)
        }
        return "source-v2:${uri}:$policy:$sources"
    }

    private fun sourceDigest(source: File, directory: File): String {
        return try {
            if (!source.exists()) return "missing"
            val validated = ArtworkAccessPolicy.allowedFile(source, listOf(directory))
                ?: return "unreadable"
            val bytes = validated.inputStream().use { input ->
                ArtworkAccessPolicy.readBounded(input)
            } ?: return "unreadable"
            digest(bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "unreadable"
        }
    }

    private suspend fun loadThumbnail(uri: Uri, allowNetwork: Boolean): Thumbnail? {
        // Resolving a station can create its fallback file. Recheck once when
        // resolution itself changes the source fingerprint.
        repeat(2) {
            currentCoroutineContext().ensureActive()
            if (!permitsThumbnail(uri)) return null

            val policy = policyKey(uri)
            val key = thumbnailKey(uri, policy)
            val remembered = rememberedThumbnail(uri)?.takeIf { it.sourceKey == key }
            var usedFallback = false
            val bitmap = remembered?.bitmap ?: readThumbnail(key) ?: when {
                usesNetworkArtwork(uri) && !allowNetwork -> reuseLoaderThumbnail(uri)
                else -> fetchThumbnail(uri) ?: run {
                    if (usesNetworkArtwork(uri) && allowNetwork) {
                        val fb = fallbackUris[uri.toString()]?.takeIf { it != Uri.EMPTY }
                        if (fb != null && permitsThumbnail(fb)) {
                            fetchThumbnail(fb)?.also { usedFallback = true }
                        } else null
                    } else null
                }
            } ?: return null

            currentCoroutineContext().ensureActive()
            val currentPolicy = policyKey(uri)
            if (permitsThumbnail(uri) &&
                currentPolicy == policy &&
                thumbnailKey(uri, currentPolicy) == key
            ) {
                if (remembered == null && !usedFallback && uri.scheme != "file") {
                    storeThumbnail(key, bitmap)
                }
                return Thumbnail(bitmap, if (usedFallback) "fallback:$key" else key, policy)
            }
        }
        return null
    }

    private suspend fun fetchThumbnail(uri: Uri): Bitmap? {
        val previewDrawable =
            BitmapArtworkLoader.loadStationPreview(
                context = cacheContext,
                uri = uri,
                maxEdgePx = THUMBNAIL_EDGE_PX,
                cacheInMemory = false
            ) as? BitmapDrawable ?: return null
        return fitThumbnail(previewDrawable.bitmap)
    }

    private fun reuseLoaderThumbnail(uri: Uri): Bitmap? {
        val rememberedDrawable =
            BitmapArtworkLoader.cachedImage(cacheContext, uri) as? BitmapDrawable
                ?: return null
        return fitThumbnail(rememberedDrawable.bitmap)
    }

    private fun thumbnailFile(key: String): File =
        File(thumbnailDirectory, thumbnailDigest(key) + ".img")

    private fun readThumbnail(key: String): Bitmap? {
        val entryFile = thumbnailFile(key)
        if (!entryFile.isFile || entryFile.length() !in 1..readableArtworkByteLimit) return null

        val encodedThumbnail = runCatching { entryFile.readBytes() }.getOrNull() ?: return null
        val decodedThumbnail = BitmapArtworkLoader.decodeBounded(encodedThumbnail) ?: return null
        return fitThumbnail(decodedThumbnail)
    }

    private fun fitThumbnail(source: Bitmap): Bitmap {
        val longestEdge = maxOf(source.width, source.height)
        if (longestEdge <= THUMBNAIL_EDGE_PX) return source

        val edgeRatio = THUMBNAIL_EDGE_PX.toFloat() / longestEdge
        val thumbnailWidth = (source.width * edgeRatio).toInt().coerceAtLeast(1)
        val thumbnailHeight = (source.height * edgeRatio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, thumbnailWidth, thumbnailHeight, true)
    }

    private fun storeThumbnail(key: String, bitmap: Bitmap) {
        val encodedThumbnail = ByteArrayOutputStream().use { pngBuffer ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngBuffer)) return
            pngBuffer.toByteArray()
        }
        if (encodedThumbnail.size > THUMBNAIL_ENTRY_BYTES) return

        runCatching {
            publishThumbnail(thumbnailFile(key), encodedThumbnail)
            pruneThumbnailFiles()
        }
    }

    /** Publishes only a completed file, using a rename within the cache directory. */
    private fun publishThumbnail(destination: File, encodedThumbnail: ByteArray) {
        if (encodedThumbnail.size > THUMBNAIL_ENTRY_BYTES) return

        val stagingFile = File.createTempFile(
            destination.name + ".",
            ".tmp",
            thumbnailDirectory
        )
        try {
            stagingFile.writeBytes(encodedThumbnail)
            stagingFile.renameTo(destination)
        } finally {
            stagingFile.delete()
        }
    }

    private fun pruneThumbnailFiles() {
        val newestFirst = thumbnailDirectory.listFiles()
            ?.filter { it.isFile && it.extension == "img" }
            ?.sortedByDescending(File::lastModified)
            ?: return

        var accountedBytes = 0L
        for (entryFile in newestFirst) {
            accountedBytes += entryFile.length()
            if (accountedBytes > THUMBNAIL_DISK_BYTES) entryFile.delete()
        }
    }

    internal fun cacheFileForTest(uri: Uri): File =
        thumbnailFile(thumbnailKey(uri, policyKey(uri)))

    private fun thumbnailDigest(value: String): String =
        digest(value.toByteArray(Charsets.UTF_8))

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val THUMBNAIL_EDGE_PX = 160
        const val THUMBNAIL_MEMORY_BYTES = 8 * 1024 * 1024
        const val THUMBNAIL_ENTRY_BYTES = 512 * 1024
        const val THUMBNAIL_DISK_BYTES = 16L * 1024 * 1024
        const val CONCURRENT_THUMBNAIL_LOADS = 3
        const val MAX_CONCURRENT_NETWORK_LOADS = 1
        const val MAX_FALLBACK_URIS = 2048
        const val INITIAL_NETWORK_THUMBNAILS = 10
        const val INITIAL_THUMBNAIL_WAIT_MS = 800L
        const val THUMBNAIL_POLL_MS = 16L
    }
}
