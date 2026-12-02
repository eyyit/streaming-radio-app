package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Downloads and publishes bounded local images for artwork-provider consumers. */
object TrackArtworkStore {
    val downloadCalls = AtomicInteger()

    private const val RETAINED_IMAGES = 64
    private const val JPEG_QUALITY = 90
    private val completedName = Regex("[a-f0-9]{64}\\.jpg")

    // Network requests and bitmap work never hold the publication lock.
    private val publicationLock = Any()

    private fun cacheDirectory(context: Context): File {
        val base = try {
            context.cacheDir.canonicalFile
        } catch (_: IOException) {
            context.cacheDir.absoluteFile
        }
        val directory = File(base, "track-art")
        directory.mkdirs()
        return directory
    }

    private fun isPublished(image: File): Boolean =
        image.isFile && image.length() > 0L

    fun cachedFile(context: Context, name: String): File? {
        if (!completedName.matches(name)) return null
        if (!AppPreferences(context).onlineArtworkEnabled) return null
        val image = File(cacheDirectory(context), name)
        return image.takeIf(::isPublished)
    }

    /**
     * Keep unrestricted names stable. Restricted downloads include a canonical,
     * length-delimited host policy so another redirect policy cannot reuse them.
     */
    private fun cacheName(address: String, hosts: Set<String>?): String {
        val identity = if (hosts == null) {
            address
        } else {
            val normalizedHosts = hosts.map { it.lowercase(Locale.ROOT) }
                .toSortedSet()
            val policy = buildString {
                for (host in normalizedHosts) {
                    append(host.length)
                    append(':')
                    append(host)
                }
            }
            "restricted-artwork-v1\u0000$policy\u0000$address"
        }
        return PlaylistM3uCodec.stableKey(identity) + ".jpg"
    }

    private fun acceptsAddress(address: String, hosts: Set<String>?): Boolean {
        val parsed = try {
            SafeHttp.checkedUrl(
                address,
                allowHttp = BuildConfig.DEBUG,
                allowedHosts = hosts
            )
        } catch (_: IOException) {
            return false
        }
        return parsed.protocol == "https" || parsed.protocol == "http"
    }

    suspend fun fetch(
        context: Context,
        url: String,
        currentTrack: Boolean = false,
        allowedHosts: Set<String>? = null
    ): Uri? = withContext(
        if (currentTrack) ArtworkWorkScheduler.trackDispatcher
        else ArtworkWorkScheduler.dispatcher
    ) {
        if (!acceptsAddress(url, allowedHosts)) return@withContext null
        if (!AppPreferences(context).onlineArtworkEnabled) return@withContext null

        val name = cacheName(url, allowedHosts)
        val destination = File(cacheDirectory(context), name)
        val alreadyCached = isPublished(destination)
        if (!alreadyCached &&
            !downloadAndPublish(context, url, allowedHosts, destination)
        ) return@withContext null

        currentCoroutineContext().ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) return@withContext null
        if (!alreadyCached) markUsedAndPrune(context, destination)
        ArtworkContentProvider.contentUriForFile(context, "track", name, destination)
    }

    private suspend fun downloadAndPublish(
        context: Context,
        address: String,
        hosts: Set<String>?,
        destination: File
    ): Boolean {
        downloadCalls.incrementAndGet()
        val encoded = try {
            SafeHttp.getBytes(
                address,
                ArtworkAccessPolicy.MAX_BYTES,
                StationCatalog.HTTP_AGENT,
                allowHttp = BuildConfig.DEBUG,
                allowedHosts = hosts
            )
        } catch (_: IOException) {
            return false
        }
        currentCoroutineContext().ensureActive()

        val inspection = ArtworkDecodePlan.inspect(encoded) ?: return false
        val pixels = inspection.decode(ArtworkAccessPolicy.MAX_DIMENSION) ?: return false
        var staging: File? = null
        try {
            val pending = File.createTempFile("pending-", ".tmp", cacheDirectory(context))
            staging = pending
            currentCoroutineContext().ensureActive()
            if (!AppPreferences(context).onlineArtworkEnabled) return false

            // The established disk/provider format is JPEG at quality 90.
            // Source transparency is intentionally not retained in this cache.
            pending.outputStream().use { output ->
                check(pixels.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output))
            }
            currentCoroutineContext().ensureActive()
            publishIfAbsent(destination, pending)
            return true
        } finally {
            pixels.recycle()
            staging?.delete()
        }
    }

    private fun publishIfAbsent(destination: File, pending: File) {
        synchronized(publicationLock) {
            // Both worker lanes can finish the same download. Reuse whichever
            // complete image was published first.
            if (isPublished(destination)) return
            val publication = AtomicFile(destination)
            val output = publication.startWrite()
            try {
                pending.inputStream().use { input -> input.copyTo(output) }
                publication.finishWrite(output)
            } catch (failure: Throwable) {
                publication.failWrite(output)
                throw failure
            }
        }
    }

    private fun markUsedAndPrune(context: Context, current: File) {
        synchronized(publicationLock) {
            current.setLastModified(System.currentTimeMillis())
            val completed = cacheDirectory(context).listFiles()
                ?.filter { it.extension == "jpg" }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            for (image in completed.drop(RETAINED_IMAGES)) {
                if (image != current) image.delete()
            }
        }
    }
}

/**
 * A bounded encoded image and its inspected dimensions.
 *
 * Stores and views share the same inspection and power-of-two sampling rules.
 * Each decode gets fresh pixel options; inspection options never allocate pixels.
 */
internal class ArtworkDecodePlan private constructor(
    private val encoded: ByteArray,
    val width: Int,
    val height: Int
) {
    companion object {
        fun inspect(encoded: ByteArray): ArtworkDecodePlan? {
            if (encoded.isEmpty() || encoded.size > ArtworkAccessPolicy.MAX_BYTES) return null

            val measurement = BitmapFactory.Options()
            measurement.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size, measurement)

            val measuredWidth = measurement.outWidth
            val measuredHeight = measurement.outHeight
            if (measuredWidth <= 0 || measuredHeight <= 0) return null
            return ArtworkDecodePlan(encoded, measuredWidth, measuredHeight)
        }
    }

    private fun sampleFor(edge: Int): Int? {
        var divisor = 1
        val largestDimension = maxOf(width, height).toLong()
        while ((largestDimension + divisor - 1L) / divisor > edge) {
            if (divisor > Int.MAX_VALUE / 2) return null
            divisor *= 2
        }
        return divisor
    }

    fun decode(maxEdgePx: Int, unscaledArgb: Boolean = false): Bitmap? {
        if (maxEdgePx <= 0) return null
        val edge = minOf(maxEdgePx, ArtworkAccessPolicy.MAX_DIMENSION)
        val divisor = sampleFor(edge) ?: return null
        val pixels = BitmapFactory.Options()
        pixels.inSampleSize = divisor
        if (unscaledArgb) {
            pixels.inScaled = false
            pixels.inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, pixels)
            ?: return null
        if (decoded.width <= edge && decoded.height <= edge) return decoded

        // Decoder output is checked independently of its advertised dimensions.
        decoded.recycle()
        return null
    }
}
