package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.AtomicFile
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.ArtworkAccessPolicy.Address
import com.impostorlabs.streamingradio.playback.ArtworkAccessPolicy.RouteKind
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns saved station logos, local fallback cards and bounded directory searches. */
object StationArtworkStore {
    internal const val MAX_AUTOMATIC_CANDIDATES = 5

    private const val SEARCH_RESULT_LIMIT = 20
    private const val PREVIEW_EDGE = 384
    private const val PREVIEW_BYTES = 96 * 1024
    private const val REQUEST_SPACING_MS = 75L
    private const val SEARCH_VERSION = 4
    private const val PREFERENCES_NAME = "station_artwork_checks"
    private const val AUTOMATIC_FILE_LIMIT = 128
    private const val AUTOMATIC_BYTE_LIMIT = 64L * 1024 * 1024
    private const val CANDIDATE_FILE_LIMIT = 64
    private const val CANDIDATE_BYTE_LIMIT = 32L * 1024 * 1024

    private val candidateName = Regex("[a-f0-9]{64}\\.jpg")
    private val stationImageName = Regex("[a-f0-9]{64}(?:-sample)?\\.jpg")

    data class ImageCandidate(
        val name: String,
        val url: String,
        val cacheName: String,
        val bytes: ByteArray
    )

    sealed class CandidateSearch {
        data class Found(val images: List<ImageCandidate>) : CandidateSearch()
        object NoResults : CandidateSearch()
        object DirectoryFailed : CandidateSearch()
        object DownloadFailed : CandidateSearch()
        object LowQuality : CandidateSearch()
        object Disabled : CandidateSearch()
    }

    private data class OriginalImage(
        val file: File,
        val inspection: ArtworkDecodePlan
    )

    private data class QualificationCacheEntry(
        val length: Long,
        val lastModified: Long,
        val qualified: Boolean
    )

    private val activeStations = MutableStateFlow<Set<String>>(emptySet())
    val loading: StateFlow<Set<String>> = activeStations

    private val artworkRevisions = MutableStateFlow(0L)
    val revisions: StateFlow<Long> = artworkRevisions

    private val activeCounts = mutableMapOf<String, Int>()
    private val qualificationCache = ConcurrentHashMap<String, QualificationCacheEntry>()
    private val selectionMutex = Mutex()
    private val publicationLock = Any()
    private val candidateLock = Any()
    private val fallbackLocks = Array(32) { Any() }
    private val attemptScopes = AutomaticArtworkAttemptScopes()

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private fun canonicalBase(directory: File): File =
        try {
            directory.canonicalFile
        } catch (_: IOException) {
            directory.absoluteFile
        }

    private fun artworkDirectory(context: Context): File {
        val directory = File(canonicalBase(context.filesDir), RouteKind.STATION.directoryName)
        directory.mkdirs()
        return directory
    }

    private fun candidateDirectory(context: Context): File {
        val directory = File(canonicalBase(context.cacheDir), "station-art-originals")
        directory.mkdirs()
        return directory
    }

    private fun stationKey(station: RadioStation): String =
        PlaylistM3uCodec.stableKey(station.channelId)

    private fun prefersGeneric(context: Context, id: String): Boolean =
        preferences(context).getBoolean("generic-$id", false)

    private fun updateLoading(ids: Set<String>, entering: Boolean) {
        synchronized(activeCounts) {
            for (id in ids) {
                if (entering) {
                    activeCounts[id] = (activeCounts[id] ?: 0) + 1
                } else {
                    val remaining = (activeCounts[id] ?: 1) - 1
                    if (remaining > 0) activeCounts[id] = remaining
                    else activeCounts.remove(id)
                }
            }
            activeStations.value = activeCounts.keys.toSet()
        }
    }

    private suspend fun <T> reportLoading(
        ids: Set<String>,
        operation: suspend () -> T
    ): T {
        updateLoading(ids, entering = true)
        return try {
            operation()
        } finally {
            updateLoading(ids, entering = false)
        }
    }

    fun beginServiceLaunch() {
        attemptScopes.service.reset()
    }

    fun isGeneric(context: Context, station: RadioStation): Boolean =
        prefersGeneric(context, stationKey(station))

    /** Fast in-memory selection fingerprint for UI diffing without disk I/O. */
    fun selectionFingerprint(context: Context, station: RadioStation): String {
        val id = stationKey(station)
        val state = preferences(context)
        return "${state.getBoolean("generic-$id", false)}:" +
            "${state.getString("source-$id", "").orEmpty()}:" +
            state.getString("chosen-$id", "").orEmpty()
    }

    fun hasDownloaded(context: Context, station: RadioStation): Boolean {
        if (!AppPreferences.isOnlineArtworkEnabled(context)) return false
        val id = stationKey(station)
        if (prefersGeneric(context, id)) return false
        val source = File(artworkDirectory(context), "$id.jpg")
        if (!source.isFile) {
            qualificationCache.remove(source.path)
            return false
        }
        val length = source.length()
        val lastModified = source.lastModified()
        qualificationCache[source.path]?.let { cached ->
            if (cached.length == length && cached.lastModified == lastModified) {
                return cached.qualified
            }
        }
        return hasUsableLogo(context, station)
    }

    /** Choosing the local card preserves the downloaded image for a later choice. */
    suspend fun useGeneric(context: Context, station: RadioStation): Boolean =
        withContext(ArtworkWorkScheduler.decodeDispatcher) {
            currentCoroutineContext().ensureActive()
            synchronized(publicationLock) {
                val id = stationKey(station)
                val committed = preferences(context).edit()
                    .putBoolean("generic-$id", true)
                    .putBoolean("manual-$id", true)
                    .putBoolean("automatic-$id", false)
                    .commit()
                if (committed) {
                    AppPreferences(context).saveCustomArtworkPath(station.channelId, null)
                    artworkRevisions.value += 1L
                }
                committed
            }
        }

    private fun inspectBytes(encoded: ByteArray): ArtworkDecodePlan? =
        try {
            ArtworkDecodePlan.inspect(encoded)
        } catch (_: RuntimeException) {
            null
        }

    private fun inspectFile(source: File): ArtworkDecodePlan? {
        return try {
            if (!source.isFile ||
                source.length() !in 1..ArtworkAccessPolicy.MAX_BYTES.toLong()
            ) return null
            val encoded = source.inputStream().use { input ->
                ArtworkAccessPolicy.readBounded(input)
            } ?: return null
            inspectBytes(encoded)
        } catch (_: IOException) {
            null
        }
    }

    private fun ArtworkDecodePlan.qualifiesAsLogo(): Boolean =
        StationLogoQuality.accepts(width, height)

    /**
     * New selections retain the original dimensions alongside the sampled file.
     * The length/mtime binding prevents stale dimensions from validating a
     * replacement image. Older files retain their existing header-based check.
     */
    private fun qualifiesSavedLogo(context: Context, source: File): Boolean {
        if (!source.isFile) {
            qualificationCache.remove(source.path)
            return false
        }
        val length = source.length()
        val lastModified = source.lastModified()
        qualificationCache[source.path]?.let { cached ->
            if (cached.length == length && cached.lastModified == lastModified) {
                return cached.qualified
            }
        }
        val id = source.nameWithoutExtension
        val dimensions = preferences(context).getString("source-$id", null)
            ?.split(':')
        val qualified = if (dimensions?.size == 4 &&
            dimensions[2].toLongOrNull() == length &&
            dimensions[3].toLongOrNull() == lastModified
        ) {
            val width = dimensions[0].toIntOrNull()
            val height = dimensions[1].toIntOrNull()
            width != null && height != null && StationLogoQuality.accepts(width, height)
        } else {
            inspectFile(source)?.qualifiesAsLogo() == true
        }
        qualificationCache[source.path] = QualificationCacheEntry(length, lastModified, qualified)
        return qualified
    }

    private fun hasUsableLogo(context: Context, station: RadioStation): Boolean =
        synchronized(publicationLock) {
            if (isGeneric(context, station)) return@synchronized false
            val source = File(artworkDirectory(context), "${stationKey(station)}.jpg")
            qualifiesSavedLogo(context, source)
        }

    private fun canServeDownloaded(context: Context, source: File): Boolean {
        if (!AppPreferences.isOnlineArtworkEnabled(context)) return false
        if (prefersGeneric(context, source.nameWithoutExtension)) return false
        return qualifiesSavedLogo(context, source)
    }

    /**
     * Station addresses reserve version 0 for offline artwork and 1 for an
     * explicit generic choice. Downloaded images use their mtime, at least 2.
     */
    private fun addressVersion(context: Context, id: String, image: File): Long =
        when {
            prefersGeneric(context, id) -> 1L
            !AppPreferences.isOnlineArtworkEnabled(context) -> 0L
            else -> image.lastModified().coerceAtLeast(2L)
        }

    fun uri(context: Context, station: RadioStation): Uri {
        val id = stationKey(station)
        val image = File(artworkDirectory(context), "$id.jpg")
        val version = addressVersion(context, id, image)
        return Uri.parse(
            ArtworkAccessPolicy.contentAddress(
                authority = ArtworkContentProvider.providerAuthority(context),
                address = Address(RouteKind.STATION, id),
                versions = mapOf("v" to version)
            )
        )
    }

    fun file(context: Context, id: String): File? {
        if (!Address(RouteKind.STATION, id).usesStationLookup) return null
        val directory = artworkDirectory(context)
        val downloaded = File(directory, "$id.jpg")
        synchronized(publicationLock) {
            if (canServeDownloaded(context, downloaded)) return downloaded
        }

        val catalog = StationCatalog.get(context)
        val station = (catalog.all() + catalog.starred())
            .firstOrNull { stationKey(it) == id } ?: return null
        val stationLock = fallbackLocks[(id.hashCode() and Int.MAX_VALUE) % fallbackLocks.size]
        synchronized(stationLock) {
            synchronized(publicationLock) {
                if (canServeDownloaded(context, downloaded)) return downloaded
                val fallback = File(directory, "$id-sample.jpg")
                if (fallback.isFile && fallback.length() > 0L) return fallback
                writeFallback(fallback, id, station.title)
                pruneAutomaticArtworkLocked(context, current = fallback)
                return fallback
            }
        }
    }

    private fun writeFallback(destination: File, id: String, title: String) {
        val palette = intArrayOf(
            0xff24576b.toInt(),
            0xff5e3d75.toInt(),
            0xff744536.toInt(),
            0xff285e51.toInt(),
            0xff3c4a7a.toInt()
        )
        val background = palette[id.take(6).toInt(16) % palette.size]
        val card = Bitmap.createBitmap(PREVIEW_EDGE, PREVIEW_EDGE, Bitmap.Config.ARGB_8888)
        try {
            val drawing = Canvas(card)
            drawing.drawColor(background)

            val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            brush.color = Color.WHITE
            brush.alpha = 22
            drawing.drawCircle(330f, 48f, 200f, brush)

            brush.alpha = 255
            brush.textSize = 132f
            brush.textAlign = Paint.Align.CENTER
            brush.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            val initials = title.split(Regex("\\s+"))
                .mapNotNull { word -> word.firstOrNull { character -> character.isLetter() } }
                .take(2)
                .joinToString("")
                .uppercase()
                .ifBlank { "FM" }
            drawing.drawText(initials, 192f, 230f, brush)

            val publication = AtomicFile(destination)
            val output = publication.startWrite()
            try {
                check(card.compress(Bitmap.CompressFormat.JPEG, 90, output))
                publication.finishWrite(output)
            } catch (failure: Throwable) {
                publication.failWrite(output)
                throw failure
            }
        } finally {
            card.recycle()
        }
    }

    private fun isNetworkAddress(address: String): Boolean =
        address.startsWith("https://") || address.startsWith("http://")

    private fun normalizedName(name: String): String =
        name.lowercase().filter { character -> character.isLetterOrDigit() }

    /** Stream identity wins, then station name, followed by directory popularity. */
    fun candidateUrls(
        station: RadioStation,
        logos: List<DirectoryLookupClient.DirectoryLogo>
    ): List<String> {
        val streamMatch = logos.firstOrNull { entry ->
            station.availableFeeds().any { feed -> feed.endpointUrl == entry.stream }
        }
        val popular = logos.sortedByDescending { entry -> entry.votes }
        val wantedName = normalizedName(station.title)
        val nameMatch = popular.firstOrNull { normalizedName(it.name) == wantedName }
        val ranked = listOfNotNull(streamMatch?.url, nameMatch?.url) +
            popular.map { it.url }

        val unique = linkedSetOf<String>()
        for (address in ranked) {
            if (isNetworkAddress(address)) unique.add(address)
            if (unique.size == SEARCH_RESULT_LIMIT) break
        }
        return unique.toList()
    }

    /**
     * Preserve bounded original bytes until selection. Inspecting a resampled
     * track-cache JPEG would incorrectly reject wide, high-resolution originals.
     */
    private suspend fun fetchOriginal(context: Context, address: String): OriginalImage? {
        currentCoroutineContext().ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) return null
        if (!isNetworkAddress(address)) return null

        val directory = candidateDirectory(context)
        val name = PlaylistM3uCodec.stableKey(address) + ".jpg"
        val destination = File(directory, name)
        synchronized(candidateLock) {
            inspectFile(destination)?.let {
                destination.setLastModified(System.currentTimeMillis())
                return OriginalImage(destination, it)
            }
        }

        val encoded = try {
            BitmapArtworkLoader.downloadPublicArtworkBytes(context, address)
        } catch (_: IOException) {
            return null
        }
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) return null
        val inspection = inspectBytes(encoded) ?: return null

        synchronized(candidateLock) {
            val publication = AtomicFile(destination)
            val output = publication.startWrite()
            try {
                output.write(encoded)
                callerContext.ensureActive()
                publication.finishWrite(output)
            } catch (failure: Throwable) {
                publication.failWrite(output)
                throw failure
            }
            destination.setLastModified(System.currentTimeMillis())
            val completed = directory.listFiles().orEmpty()
                .filter { it.isFile && candidateName.matches(it.name) }
            pruneToBudget(
                completed,
                CANDIDATE_FILE_LIMIT,
                CANDIDATE_BYTE_LIMIT,
                destination
            )
        }
        return OriginalImage(destination, inspection)
    }

    private class SearchProgress {
        val images = mutableListOf<ImageCandidate>()
        var failedDownloads = 0
        var rejectedDimensions = 0

        fun outcome(): CandidateSearch = when {
            images.isNotEmpty() -> CandidateSearch.Found(images)
            rejectedDimensions > 0 -> CandidateSearch.LowQuality
            failedDownloads > 0 -> CandidateSearch.DownloadFailed
            else -> CandidateSearch.NoResults
        }
    }

    suspend fun searchCandidates(
        context: Context,
        station: RadioStation,
        query: String,
        onDownloading: (() -> Unit)? = null
    ): CandidateSearch = withContext(ArtworkWorkScheduler.networkContext) {
        if (!AppPreferences(context).onlineArtworkEnabled) {
            return@withContext CandidateSearch.Disabled
        }
        val searchText = query.trim().take(120)
        if (searchText.length < 2) return@withContext CandidateSearch.NoResults
        val lookup = DirectoryLookupClient.searchArtwork(searchText, 80, 8_000)
        if (lookup is DirectoryLookupClient.LogoSearchOutcome.Failure) {
            return@withContext CandidateSearch.DirectoryFailed
        }
        val entries = (lookup as DirectoryLookupClient.LogoSearchOutcome.Success).logos
        val addresses = candidateUrls(station, entries)
        if (addresses.isEmpty()) return@withContext CandidateSearch.NoResults

        onDownloading?.invoke()
        val progress = SearchProgress()
        for ((position, address) in addresses.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (position != 0) delay(REQUEST_SPACING_MS)
            if (!AppPreferences(context).onlineArtworkEnabled) {
                return@withContext CandidateSearch.Disabled
            }

            val original = try {
                fetchOriginal(context, address)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (original == null) {
                progress.failedDownloads++
                continue
            }
            if (!original.inspection.qualifiesAsLogo()) {
                progress.rejectedDimensions++
                continue
            }

            val preview = runCatching {
                encodePreview(original.inspection)
            }.getOrNull() ?: continue
            val title = entries.firstOrNull { it.url == address }?.name ?: station.title
            progress.images.add(ImageCandidate(title, address, original.file.name, preview))
        }
        currentCoroutineContext().ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) CandidateSearch.Disabled
        else progress.outcome()
    }

    /** At most twenty 384px previews, each limited to 96KiB. */
    private fun encodePreview(inspection: ArtworkDecodePlan): ByteArray? {
        if (!inspection.qualifiesAsLogo()) return null
        val preview = inspection.decode(PREVIEW_EDGE) ?: return null
        return try {
            val encoded = ByteArrayOutputStream()
            val compressed = preview.compress(Bitmap.CompressFormat.JPEG, 85, encoded)
            if (compressed && encoded.size() <= PREVIEW_BYTES) encoded.toByteArray()
            else null
        } finally {
            preview.recycle()
        }
    }

    suspend fun useCandidate(
        context: Context,
        station: RadioStation,
        candidate: ImageCandidate
    ): Boolean = withContext(ArtworkWorkScheduler.decodeDispatcher) {
        if (!AppPreferences(context).onlineArtworkEnabled) return@withContext false
        if (!isNetworkAddress(candidate.url)) return@withContext false
        val expectedName = PlaylistM3uCodec.stableKey(candidate.url) + ".jpg"
        if (candidate.cacheName != expectedName) return@withContext false

        val original = File(candidateDirectory(context), expectedName)
        // Retain compatibility with candidates created before the original cache.
        val source = original.takeIf { it.isFile }
            ?: TrackArtworkStore.cachedFile(context, candidate.cacheName)
            ?: return@withContext false
        if (inspectFile(source)?.qualifiesAsLogo() != true) return@withContext false
        commitSelection(context, station, source, candidate.url, manual = true)
    }

    private fun copyAtomically(
        destination: AtomicFile,
        source: File,
        beforeFinish: () -> Unit
    ) {
        val output = destination.startWrite()
        try {
            source.inputStream().use { input -> input.copyTo(output) }
            beforeFinish()
            destination.finishWrite(output)
        } catch (failure: Throwable) {
            destination.failWrite(output)
            throw failure
        }
    }

    private fun restoreSelectionPreferences(
        state: SharedPreferences,
        keys: Set<String>,
        snapshot: Map<String, *>
    ): Boolean {
        val editor = state.edit()
        keys.forEach { editor.remove(it) }
        snapshot.forEach { (name, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(name, value)
                is String -> editor.putString(name, value)
            }
        }
        return editor.commit()
    }

    private fun prepareSelection(context: Context, inspection: ArtworkDecodePlan): File? {
        val pixels = inspection.decode(ArtworkAccessPolicy.MAX_DIMENSION) ?: return null
        var pending: File? = null
        try {
            val file = File.createTempFile("selection-", ".tmp", artworkDirectory(context))
            pending = file
            file.outputStream().use { output ->
                if (!pixels.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                    throw IOException("Station image encoding failed")
                }
            }
            if (file.length() !in 1..ArtworkAccessPolicy.MAX_BYTES.toLong()) {
                throw IOException("Station image exceeds the cache limit")
            }
            pending = null
            return file
        } finally {
            pixels.recycle()
            pending?.delete()
        }
    }

    /**
     * Original dimensions, publication and selection preferences form one
     * recoverable transaction. Bitmap work runs before taking the publication
     * lock, so provider reads do not wait for image resampling.
     */
    private suspend fun commitSelection(
        context: Context,
        station: RadioStation,
        source: File,
        remote: String,
        manual: Boolean = false,
        automatic: Boolean = false
    ): Boolean {
        val callerContext = currentCoroutineContext()
        callerContext.ensureActive()
        val inspection = inspectFile(source) ?: return false
        if (!inspection.qualifiesAsLogo()) return false
        val prepared = try {
            prepareSelection(context, inspection)
        } catch (_: IOException) {
            null
        } ?: return false

        try {
            return withContext(NonCancellable) {
                synchronized(publicationLock) {
                    callerContext.ensureActive()
                    val settings = AppPreferences(context)
                    if (!settings.onlineArtworkEnabled) return@synchronized false
                    if (automatic && isGeneric(context, station)) return@synchronized false

                    val state = preferences(context)
                    val id = stationKey(station)
                    if (automatic && blocksAutomaticPreload(state, id)) {
                        return@synchronized false
                    }

                    val directory = artworkDirectory(context)
                    val destination = File(directory, "$id.jpg")
                    val rollback = if (destination.isFile) {
                        File.createTempFile("$id.", ".rollback", directory)
                    } else {
                        null
                    }
                    var preserveRollback = false

                    try {
                        if (rollback != null) destination.copyTo(rollback, overwrite = true)
                        preserveRollback = rollback != null

                        val recordKeys = setOf(
                            "chosen-$id",
                            "generic-$id",
                            "manual-$id",
                            "automatic-$id",
                            "source-$id"
                        )
                        val oldRecords = state.all.filterKeys { it in recordKeys }
                        val oldCustomPath = settings.customArtworkPath(station.channelId)
                        val publication = AtomicFile(destination)
                        val succeeded = ArtworkSelectionTransaction.run(
                            checkActive = { callerContext.ensureActive() },
                            publishImage = {
                                copyAtomically(publication, prepared) {
                                    callerContext.ensureActive()
                                }
                            },
                            commitPreferences = {
                                val editor = state.edit()
                                editor.putString("chosen-$id", remote)
                                editor.putBoolean("generic-$id", false)
                                editor.putBoolean("automatic-$id", automatic)
                                editor.putString(
                                    "source-$id",
                                    "${inspection.width}:${inspection.height}:" +
                                        "${destination.length()}:${destination.lastModified()}"
                                )
                                if (manual) editor.putBoolean("manual-$id", true)
                                editor.commit() && (!manual ||
                                    settings.saveCustomArtworkPathSync(station.channelId, null))
                            },
                            restoreImage = {
                                if (rollback == null) publication.delete()
                                else copyAtomically(publication, rollback) {}
                                preserveRollback = false
                            },
                            restorePreferences = {
                                val recordsRestored =
                                    restoreSelectionPreferences(state, recordKeys, oldRecords)
                                val customRestored = !manual ||
                                    settings.saveCustomArtworkPathSync(
                                        station.channelId,
                                        oldCustomPath
                                    )
                                check(recordsRestored && customRestored)
                            }
                        )
                        if (succeeded) {
                            preserveRollback = false
                            qualificationCache[destination.path] = QualificationCacheEntry(
                                length = destination.length(),
                                lastModified = destination.lastModified(),
                                qualified = true
                            )
                            artworkRevisions.value += 1L
                            // Cache maintenance must not turn a committed choice
                            // into a reported selection failure.
                            runCatching {
                                pruneAutomaticArtworkLocked(context, current = destination)
                            }
                        } else {
                            qualificationCache.remove(destination.path)
                        }
                        succeeded
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    } finally {
                        if (!preserveRollback) rollback?.delete()
                    }
                }
            }
        } finally {
            prepared.delete()
        }
    }

    internal fun candidateQueries(stationName: String): List<String> {
        val shortened = stationName.substringBefore(" - ").trim()
        val variants = linkedSetOf(
            stationName,
            shortened,
            shortened.removePrefix("Radio ")
        )
        return variants.filter { it.length >= 2 }
    }

    private suspend fun discoverAddresses(station: RadioStation): List<String> {
        for (term in candidateQueries(station.title)) {
            currentCoroutineContext().ensureActive()
            val lookup = DirectoryLookupClient.searchArtwork(term, 40, 3000)
            if (lookup !is DirectoryLookupClient.LogoSearchOutcome.Success) continue
            val matches = candidateUrls(station, lookup.logos)
            if (matches.isNotEmpty()) {
                return (listOfNotNull(station.artworkLink) + matches).distinct()
            }
        }
        return listOfNotNull(station.artworkLink)
    }

    private suspend fun downloadSelection(
        context: Context,
        station: RadioStation,
        address: String,
        automatic: Boolean = false
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) return false
        if (automatic && isGeneric(context, station)) return false

        val original = fetchOriginal(context, address) ?: return false
        if (!original.inspection.qualifiesAsLogo()) return false

        currentCoroutineContext().ensureActive()
        if (!AppPreferences(context).onlineArtworkEnabled) return false
        return commitSelection(
            context,
            station,
            original.file,
            address,
            manual = !automatic,
            automatic = automatic
        )
    }

    internal fun alternateCandidateIndices(
        urls: List<String>,
        chosen: String?,
        start: Int
    ): List<Int> {
        if (urls.isEmpty()) return emptyList()
        val alternatives = mutableListOf<Int>()
        var cursor = start.mod(urls.size)
        repeat(urls.size) {
            if (urls[cursor] != chosen) {
                alternatives.add(cursor)
                if (alternatives.size == MAX_AUTOMATIC_CANDIDATES) return alternatives
            }
            cursor = if (cursor == urls.lastIndex) 0 else cursor + 1
        }
        return alternatives
    }

    suspend fun tryNext(context: Context, station: RadioStation): String =
        withContext(ArtworkWorkScheduler.networkContext) {
            reportLoading(setOf(station.channelId)) {
                selectionMutex.withLock {
                    refreshSelection(context, station)
                }
            }
        }

    private suspend fun refreshSelection(context: Context, station: RadioStation): String {
        if (!AppPreferences(context).onlineArtworkEnabled) {
            return "Online artwork is disabled."
        }
        val addresses = discoverAddresses(station)
        if (addresses.isEmpty()) {
            return "No station images were found. Your current image is unchanged."
        }

        val state = preferences(context)
        val id = stationKey(station)
        val selected = state.getString("chosen-$id", null)
        val nextPosition = state.getInt(
            "next-$id",
            (addresses.indexOf(selected) + 1).mod(addresses.size)
        ).mod(addresses.size)
        val alternatives = alternateCandidateIndices(addresses, selected, nextPosition)
        if (alternatives.isEmpty()) {
            return "No different station image is available in the directory. Your current image is unchanged."
        }

        for (position in alternatives) {
            val saved = try {
                downloadSelection(context, station, addresses[position])
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            state.edit().putInt("next-$id", (position + 1).mod(addresses.size)).commit()
            currentCoroutineContext().ensureActive()
            if (saved) {
                return "Saved station image ${position + 1} of ${addresses.size}. Try again to use another result."
            }
        }
        return "The image sources could not be downloaded. Your current image is unchanged."
    }

    suspend fun preload(
        context: Context,
        stations: List<RadioStation>,
        pruneUnused: Boolean = true,
        changed: suspend (RadioStation) -> Unit
    ) = preloadBatch(context, stations, attemptScopes.service, pruneUnused, changed)

    /** Each preview owns its attempt budget and does not prune by subset membership. */
    suspend fun preloadPreview(
        context: Context,
        stations: List<RadioStation>,
        changed: suspend (RadioStation) -> Unit
    ) = preloadBatch(context, stations, attemptScopes.newPreview(), false, changed)

    private fun prepareSearchRecords(
        state: SharedPreferences,
        stations: List<RadioStation>
    ) {
        if (state.getInt("search-version", 0) == SEARCH_VERSION) return
        val editor = state.edit().putInt("search-version", SEARCH_VERSION)
        stations.forEach { editor.putLong(stationKey(it), 0) }
        editor.commit()
    }

    private suspend fun enrichStation(
        context: Context,
        station: RadioStation,
        settings: AppPreferences,
        state: SharedPreferences
    ): Boolean = reportLoading(setOf(station.channelId)) {
        selectionMutex.withLock {
            if (hasUsableLogo(context, station) ||
                !settings.onlineArtworkEnabled ||
                blocksAutomaticPreload(state, stationKey(station)) ||
                settings.customArtworkPath(station.channelId) != null
            ) {
                return@withLock false
            }
            var saved = false
            val directLink = station.artworkLink?.takeIf(::isNetworkAddress)
            if (directLink != null) {
                saved = try {
                    downloadSelection(context, station, directLink, automatic = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                currentCoroutineContext().ensureActive()
            }
            if (!saved && settings.onlineArtworkEnabled) {
                val directoryCandidates = discoverAddresses(station)
                    .filterNot { it == directLink }
                for (address in automaticCandidateUrls(directoryCandidates)) {
                    saved = try {
                        downloadSelection(context, station, address, automatic = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    currentCoroutineContext().ensureActive()
                    if (saved || !settings.onlineArtworkEnabled) break
                }
            }
            state.edit().putLong(stationKey(station), System.currentTimeMillis()).apply()
            saved
        }
    }

    private suspend fun preloadBatch(
        context: Context,
        stations: List<RadioStation>,
        attempts: AutomaticArtworkAttempts,
        pruneUnused: Boolean,
        changed: suspend (RadioStation) -> Unit
    ) = withContext(ArtworkWorkScheduler.networkContext) {
        val settings = AppPreferences(context)
        val state = preferences(context)
        prepareSearchRecords(state, stations)

        for (station in stations) {
            currentCoroutineContext().ensureActive()
            if (!settings.onlineArtworkEnabled) break
            if (isGeneric(context, station) ||
                hasUsableLogo(context, station) ||
                blocksAutomaticPreload(state, stationKey(station)) ||
                settings.customArtworkPath(station.channelId) != null
            ) continue

            val id = stationKey(station)
            if (!attempts.begin(id)) continue
            var completed = false
            try {
                delay(REQUEST_SPACING_MS)
                if (enrichStation(context, station, settings, state)) {
                    withContext(Dispatchers.Main) { changed(station) }
                }
                completed = true
            } finally {
                if (completed) attempts.complete(id)
                else attempts.release(id)
            }
        }
        pruneUnusedArtworkFiles(context, stations, pruneUnused)
    }

    /**
     * Only explicit manual or generic choices block automatic preload when no usable logo
     * exists on disk; legacy chosen records without a file may be refetched automatically.
     */
    private fun blocksAutomaticPreload(state: SharedPreferences, id: String): Boolean =
        state.getBoolean("manual-$id", false) ||
            state.getBoolean("generic-$id", false)

    /**
     * Older chosen records do not distinguish automatic discovery from a user
     * refresh. Preserve those ambiguous selections rather than deleting user data.
     */
    private fun hasExplicitSelection(state: SharedPreferences, id: String): Boolean =
        state.getBoolean("manual-$id", false) ||
            state.getBoolean("generic-$id", false) ||
            (state.contains("chosen-$id") && !state.getBoolean("automatic-$id", false))

    internal fun pruneUnusedArtworkFiles(
        context: Context,
        stations: List<RadioStation>,
        pruneUnused: Boolean = true
    ) {
        if (!pruneUnused) return
        val retainedIds = stations.mapTo(mutableSetOf()) { stationKey(it) }
        synchronized(publicationLock) {
            pruneAutomaticArtworkLocked(context, retainedIds)
        }
    }

    /**
     * Only complete, recognized automatic files participate in eviction.
     * Explicit selections, custom-art, pending writes and recovery files are
     * excluded. Callers hold publicationLock through selection and pruning.
     */
    private fun pruneAutomaticArtworkLocked(
        context: Context,
        retainedIds: Set<String>? = null,
        current: File? = null
    ) {
        val state = preferences(context)
        val stored = artworkDirectory(context).listFiles().orEmpty()
        val automatic = stored.filter { image ->
            image.isFile &&
                stationImageName.matches(image.name) &&
                !hasExplicitSelection(
                    state,
                    image.nameWithoutExtension.removeSuffix("-sample")
                )
        }
        for (image in automatic) {
            val owner = image.nameWithoutExtension.removeSuffix("-sample")
            if (retainedIds != null && owner !in retainedIds && image != current) {
                if (image.delete()) qualificationCache.remove(image.path)
            }
        }
        pruneToBudget(
            automatic.filter { it.isFile },
            AUTOMATIC_FILE_LIMIT,
            AUTOMATIC_BYTE_LIMIT,
            current
        )
    }

    private fun pruneToBudget(
        files: List<File>,
        fileLimit: Int,
        byteLimit: Long,
        current: File?
    ) {
        var remainingCount = files.size
        var remainingBytes = files.sumOf { it.length() }
        val oldestFirst = files.sortedWith(
            compareBy<File> { it.lastModified() }.thenBy { it.name }
        )
        for (image in oldestFirst) {
            if (remainingCount <= fileLimit && remainingBytes <= byteLimit) break
            if (image == current) continue
            val bytes = image.length()
            if (image.delete()) {
                qualificationCache.remove(image.path)
                remainingCount--
                remainingBytes -= bytes
            }
        }
    }

    internal fun automaticCandidateUrls(urls: List<String>): List<String> =
        urls.distinct().take(MAX_AUTOMATIC_CANDIDATES)
}

internal class AutomaticArtworkAttemptScopes {
    val service = AutomaticArtworkAttempts()

    fun newPreview(): AutomaticArtworkAttempts = AutomaticArtworkAttempts()
}

internal class AutomaticArtworkAttempts {
    private enum class Status {
        Running,
        Completed
    }

    private val stations = mutableMapOf<String, Status>()

    @Synchronized
    fun begin(id: String): Boolean {
        if (stations.containsKey(id)) return false
        stations[id] = Status.Running
        return true
    }

    @Synchronized
    fun complete(id: String) {
        stations[id] = Status.Completed
    }

    @Synchronized
    fun release(id: String) {
        if (stations[id] == Status.Running) stations.remove(id)
    }

    @Synchronized
    fun reset() {
        stations.clear()
    }
}
