package com.impostorlabs.streamingradio.playback

import android.os.SystemClock
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

object TrackArtworkResolver {
    data class RecordingMeta(
        val coverUrl: String?,
        val recordingTitle: String? = null,
        val artistCredit: String? = null,
        val releaseTitle: String? = null,
        val releaseYear: Int? = null,
        val lengthMs: Long? = null
    )

    sealed class ArtworkLookupOutcome {
        data class Found(val meta: RecordingMeta) : ArtworkLookupOutcome()
        object NotFound : ArtworkLookupOutcome()
        data class TemporaryFailure(
            val retryAfterSeconds: Long? = null
        ) : ArtworkLookupOutcome()
    }

    val lookupCalls = AtomicInteger(0)

    private const val MAX_CACHE_ENTRIES = 256
    private const val MAX_SEARCH_BYTES = 2 * 1024 * 1024
    private const val MAX_PROBE_BYTES = 5 * 1024 * 1024
    private const val MUSICBRAINZ_REQUEST_SPACING_MS = 1_100L
    private const val DEEZER_REQUEST_SPACING_MS = 250L

    // Maintained application contact published in docs/privacy.html.
    private val USER_AGENT =
        "StreamingRadio/${BuildConfig.VERSION_NAME} " +
            "(Impostor Labs; mailto:impostor.labs@gmail.com)"

    private val lifecycleGuard = Any()
    private val lookupGate = Mutex()
    private val storedResults = RecordingCache()
    private val requestSchedule = RequestSchedule()
    private val deezerGate = Mutex()
    private var nextDeezerMs = 0L
    private var revision = 0L

    private data class RecordingIdentity(
        val artist: String,
        val track: String
    ) {
        fun encoded(): String = "${escape(artist)}|${escape(track)}"

        companion object {
            fun from(performer: String, title: String): RecordingIdentity =
                RecordingIdentity(
                    performer.trim().lowercase(Locale.ROOT),
                    title.trim().lowercase(Locale.ROOT)
                )

            fun decode(value: String): RecordingIdentity? {
                val boundary = value.indexOf('|')
                if (boundary < 0 || value.indexOf('|', boundary + 1) >= 0) {
                    return null
                }
                return RecordingIdentity(
                    unescape(value.substring(0, boundary)),
                    unescape(value.substring(boundary + 1))
                )
            }

            private fun escape(value: String): String =
                value.replace("%", "%25").replace("|", "%7C")

            private fun unescape(value: String): String =
                value.replace("%7C", "|").replace("%25", "%")
        }
    }

    fun cacheKey(performer: String, title: String): String =
        RecordingIdentity.from(performer, title).encoded()

    fun matchingAlternative(
        performer: String,
        title: String,
        candidate: RecordingMeta,
        excludedUrls: Set<String>
    ): RecordingMeta? =
        CandidateVerification.match(performer, title, candidate, excludedUrls)

    /** Accepts either a strict match or a guarded fuzzy match returned by [lookupRecording]. */
    fun acceptLookupCandidate(
        performer: String,
        title: String,
        candidate: RecordingMeta,
        excludedUrls: Set<String>
    ): RecordingMeta? =
        CandidateVerification.match(performer, title, candidate, excludedUrls)
            ?: CandidateVerification.matchFuzzy(performer, title, candidate, excludedUrls)

    suspend fun lookupRecording(
        performer: String,
        title: String,
        excludedUrls: Set<String> = emptySet()
    ): ArtworkLookupOutcome = withContext(ArtworkWorkScheduler.trackDispatcher) {
        val requestedArtist = performer.trim()
        val requestedTitle = title.trim()
        if (requestedArtist.isEmpty() || requestedTitle.isEmpty()) {
            return@withContext ArtworkLookupOutcome.NotFound
        }

        val identity = RecordingIdentity.from(requestedArtist, requestedTitle)
        val omittedCovers = excludedUrls.toSet()

        lookupGate.withLock {
            currentCoroutineContext().ensureActive()
            val lookupRevision = synchronized(lifecycleGuard) {
                storedResults.find(identity, omittedCovers)?.let {
                    return@withLock it
                }
                requestSchedule.retryDelay()?.let {
                    return@withLock ArtworkLookupOutcome.TemporaryFailure(it)
                }
                lookupCalls.incrementAndGet()
                revision
            }

            try {
                val completed = searchCatalog(
                    requestedArtist,
                    requestedTitle,
                    omittedCovers
                )
                currentCoroutineContext().ensureActive()
                requestSchedule.recordSuccess(lookupRevision)

                val verified = completed.meta
                if (verified != null) {
                    storedResults.store(identity, verified, lookupRevision)
                    ArtworkLookupOutcome.Found(verified)
                } else {
                    if (completed.cacheableMiss) {
                        storedResults.store(identity, null, lookupRevision)
                    }
                    ArtworkLookupOutcome.NotFound
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SafeHttp.HttpStatusException) {
                requestSchedule.recordFailure(
                    failure.retryAfterSeconds,
                    lookupRevision
                )
            } catch (_: IOException) {
                requestSchedule.recordFailure(null, lookupRevision)
            } catch (_: JSONException) {
                requestSchedule.recordFailure(null, lookupRevision)
            }
        }
    }

    fun clearCacheForTest() {
        synchronized(lifecycleGuard) {
            revision++
            storedResults.reset(revision)
            requestSchedule.reset(revision)
            lookupCalls.set(0)
        }
    }

    fun seedCacheForTest(key: String, meta: RecordingMeta?) {
        val identity = RecordingIdentity.decode(key) ?: return
        synchronized(lifecycleGuard) {
            storedResults.store(identity, meta, revision)
        }
    }

    private data class SearchCompletion(
        val meta: RecordingMeta?,
        val cacheableMiss: Boolean = false
    )

    private suspend fun searchCatalog(
        artist: String,
        track: String,
        omittedCovers: Set<String>
    ): SearchCompletion {
        val examinedCovers = HashSet<String>()
        var usedProbes = 0
        var completedQueries = true

        var musicBrainzFailure: Exception? = null
        for (expression in CatalogSearchTerms.musicBrainzQueries(artist, track)) {
            currentCoroutineContext().ensureActive()
            if (usedProbes >= ReleaseCatalog.MAX_ARTWORK_PROBES) {
                completedQueries = false
                break
            }

            val queryParameter = URLEncoder.encode(expression, "UTF-8")
            val response = try {
                requestSchedule.runSearch {
                    SafeHttp.getText(
                        url = "https://musicbrainz.org/ws/2/recording/" +
                            "?query=$queryParameter&fmt=json&limit=100",
                        maxBytes = MAX_SEARCH_BYTES,
                        userAgent = USER_AGENT
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SafeHttp.HttpStatusException) {
                musicBrainzFailure = failure
                completedQueries = false
                break
            } catch (failure: IOException) {
                musicBrainzFailure = failure
                completedQueries = false
                break
            } catch (failure: JSONException) {
                musicBrainzFailure = failure
                completedQueries = false
                break
            }
            currentCoroutineContext().ensureActive()

            val selection = ReleaseCatalog.select(
                body = response,
                performer = artist,
                title = track,
                excludedUrls = omittedCovers + examinedCovers,
                probeBudget = minOf(4, ReleaseCatalog.MAX_ARTWORK_PROBES - usedProbes)
            ) { address ->
                currentCoroutineContext().ensureActive()
                examinedCovers.add(address)
                usedProbes++
                val available = CandidateVerification.probe(address)
                currentCoroutineContext().ensureActive()
                available
            }

            if (selection is ReleaseCatalog.Result.Found) {
                val accepted = matchingAlternative(
                    artist,
                    track,
                    selection.candidate,
                    omittedCovers
                )
                if (accepted != null) return SearchCompletion(accepted)
            }
        }

        // Stage 2 (fast path): Deezer public Search API fallback (~150ms, 1000x1000 cover_xl).
        // Runs before slower fuzzy MusicBrainz queries and also rescues tracks if MusicBrainz errored.
        val deezerResult = searchDeezerFallback(artist, track, omittedCovers)
        if (deezerResult != null) {
            return SearchCompletion(deezerResult)
        }

        // Stage 3: Fuzzy MusicBrainz fallback when both exact MusicBrainz and Deezer find no cover art.
        if (musicBrainzFailure == null) {
            for (expression in CatalogSearchTerms.musicBrainzFuzzyQueries(artist, track)) {
                currentCoroutineContext().ensureActive()
                if (usedProbes >= ReleaseCatalog.MAX_ARTWORK_PROBES) {
                    completedQueries = false
                    break
                }

                val queryParameter = URLEncoder.encode(expression, "UTF-8")
                val response = try {
                    requestSchedule.runSearch {
                        SafeHttp.getText(
                            url = "https://musicbrainz.org/ws/2/recording/" +
                                "?query=$queryParameter&fmt=json&limit=50",
                            maxBytes = MAX_SEARCH_BYTES,
                            userAgent = USER_AGENT
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    completedQueries = false
                    break
                }
                currentCoroutineContext().ensureActive()

                val selection = ReleaseCatalog.select(
                    body = response,
                    performer = artist,
                    title = track,
                    excludedUrls = omittedCovers + examinedCovers,
                    probeBudget = ReleaseCatalog.MAX_ARTWORK_PROBES - usedProbes,
                    fuzzy = true
                ) { address ->
                    currentCoroutineContext().ensureActive()
                    examinedCovers.add(address)
                    usedProbes++
                    val available = CandidateVerification.probe(address)
                    currentCoroutineContext().ensureActive()
                    available
                }

                if (selection is ReleaseCatalog.Result.Found) {
                    val accepted = CandidateVerification.matchFuzzy(
                        artist,
                        track,
                        selection.candidate,
                        omittedCovers
                    )
                    if (accepted != null) return SearchCompletion(accepted)
                }
            }
        }

        musicBrainzFailure?.let { throw it }

        return SearchCompletion(
            meta = null,
            cacheableMiss = omittedCovers.isEmpty() &&
                completedQueries &&
                usedProbes < ReleaseCatalog.MAX_ARTWORK_PROBES
        )
    }

    private suspend fun searchDeezerFallback(
        artist: String,
        track: String,
        omittedCovers: Set<String>
    ): RecordingMeta? {
        val (cleanArtist, cleanTrack) = CatalogSearchTerms.cleanSearchQueryText(artist, track)
        val queries = listOf(
            "$cleanArtist $cleanTrack",
            "artist:\"$artist\" track:\"$track\""
        ).map(String::trim).filter(String::isNotEmpty).distinct()

        for (query in queries) {
            currentCoroutineContext().ensureActive()
            val encoded = URLEncoder.encode(query, "UTF-8")
            val body = try {
                runDeezerSearch {
                    SafeHttp.getText(
                        url = "https://api.deezer.com/search?q=$encoded&limit=10",
                        maxBytes = MAX_SEARCH_BYTES,
                        userAgent = USER_AGENT
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return null
            }
            currentCoroutineContext().ensureActive()
            selectDeezerCandidate(body, artist, track, omittedCovers)?.let { return it }
        }
        return null
    }

    private suspend fun runDeezerSearch(request: () -> String): String = deezerGate.withLock {
        val pauseMs = (nextDeezerMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (pauseMs > 0L) delay(pauseMs)
        currentCoroutineContext().ensureActive()
        try {
            request()
        } finally {
            nextDeezerMs = SystemClock.elapsedRealtime() + DEEZER_REQUEST_SPACING_MS
        }
    }

    internal fun selectDeezerCandidate(
        body: String,
        artist: String,
        track: String,
        omittedCovers: Set<String> = emptySet()
    ): RecordingMeta? {
        val rows = try {
            JSONObject(body).optJSONArray("data") ?: return null
        } catch (_: JSONException) {
            return null
        }
        val candidates = buildList {
            for (index in 0 until rows.length()) {
                val item = rows.optJSONObject(index) ?: continue
                val title = item.optString("title").trim().takeIf { it.isNotEmpty() } ?: continue
                val titleShort = item.optString("title_short").trim().takeIf { it.isNotEmpty() }
                val artistName = item.optJSONObject("artist")?.optString("name")?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: continue
                val album = item.optJSONObject("album")
                val albumTitle = album?.optString("title")?.trim()?.takeIf { it.isNotEmpty() }
                val coverUrl = listOfNotNull(
                    album?.optString("cover_xl")?.trim(),
                    album?.optString("cover_big")?.trim()
                ).mapNotNull { CandidateVerification.secureUrl(it) }
                    .firstOrNull { url ->
                        url !in omittedCovers &&
                            !url.contains("/images/cover//") &&
                            !url.endsWith("/cover/1000x1000-000000-80-0-0.jpg")
                    } ?: continue
                val durationSec = item.optLong("duration", -1L)
                val lengthMs = if (durationSec > 0L) durationSec * 1_000L else null
                add(
                    RecordingMeta(
                        coverUrl = coverUrl,
                        recordingTitle = title,
                        artistCredit = artistName,
                        releaseTitle = albumTitle,
                        lengthMs = lengthMs
                    ) to titleShort
                )
            }
        }

        // Strict pass first so exact studio matches always win over title_short or fuzzy matches.
        for ((meta, _) in candidates) {
            CandidateVerification.match(artist, track, meta, omittedCovers)?.let { return it }
        }
        for ((meta, titleShort) in candidates) {
            if (titleShort != null &&
                titleShort != meta.recordingTitle &&
                CatalogSearchTerms.fuzzyRecordingTitleMatch(track, meta.recordingTitle.orEmpty())
            ) {
                CandidateVerification.match(
                    artist,
                    track,
                    meta.copy(recordingTitle = titleShort),
                    omittedCovers
                )?.let { return it.copy(recordingTitle = meta.recordingTitle) }
            }
        }

        // Fuzzy fallback pass with version-mismatch protection.
        for ((meta, _) in candidates) {
            CandidateVerification.matchFuzzy(artist, track, meta, omittedCovers)?.let { return it }
        }
        return null
    }

    private class RecordingCache {
        private val guard = Any()
        private val entries = LinkedHashMap<RecordingIdentity, RecordingMeta?>()
        private var activeRevision = 0L

        fun find(
            identity: RecordingIdentity,
            omittedCovers: Set<String>
        ): ArtworkLookupOutcome? = synchronized(guard) {
            if (!entries.containsKey(identity)) return@synchronized null

            val saved = entries[identity]
            val outcome = if (saved == null) {
                if (omittedCovers.isNotEmpty()) return@synchronized null
                ArtworkLookupOutcome.NotFound
            } else {
                val address = CandidateVerification.secureUrl(saved.coverUrl)
                    ?: return@synchronized null
                if (address in omittedCovers) return@synchronized null
                ArtworkLookupOutcome.Found(saved.copy(coverUrl = address))
            }

            moveToNewest(identity, saved)
            outcome
        }

        fun store(
            identity: RecordingIdentity,
            meta: RecordingMeta?,
            expectedRevision: Long
        ) {
            synchronized(guard) {
                if (expectedRevision != activeRevision) return
                moveToNewest(identity, meta)
                while (entries.size > MAX_CACHE_ENTRIES) {
                    val oldest = entries.entries.iterator()
                    oldest.next()
                    oldest.remove()
                }
            }
        }

        fun reset(newRevision: Long) {
            synchronized(guard) {
                entries.clear()
                activeRevision = newRevision
            }
        }

        private fun moveToNewest(
            identity: RecordingIdentity,
            meta: RecordingMeta?
        ) {
            entries.remove(identity)
            entries[identity] = meta
        }
    }

    private class RequestSchedule {
        private val guard = Any()
        private val requestGate = Mutex()
        private var nextSearchMs = 0L
        private var retryDeadlineMs = 0L
        private var consecutiveFailures = 0
        private var activeRevision = 0L

        fun retryDelay(): Long? = synchronized(guard) {
            val outstandingMs = retryDeadlineMs - SystemClock.elapsedRealtime()
            if (outstandingMs <= 0L) null else (outstandingMs + 999L) / 1_000L
        }

        /**
         * Hold one coroutine gate across scheduling and the actual request.
         * Start the next interval at completion, including failures, so delayed
         * dispatch or a slow request cannot compress subsequent request spacing.
         */
        suspend fun runSearch(request: () -> String): String = requestGate.withLock {
            while (true) {
                currentCoroutineContext().ensureActive()
                val pauseMs = synchronized(guard) {
                    (nextSearchMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                }
                if (pauseMs == 0L) break
                delay(pauseMs)
            }

            currentCoroutineContext().ensureActive()
            try {
                request()
            } finally {
                synchronized(guard) {
                    nextSearchMs =
                        SystemClock.elapsedRealtime() + MUSICBRAINZ_REQUEST_SPACING_MS
                }
            }
        }

        fun recordSuccess(expectedRevision: Long) {
            synchronized(guard) {
                if (expectedRevision == activeRevision) {
                    consecutiveFailures = 0
                }
            }
        }

        fun recordFailure(
            suggestedSeconds: Long?,
            expectedRevision: Long
        ): ArtworkLookupOutcome.TemporaryFailure {
            val retrySeconds = synchronized(guard) {
                val backoff = if (expectedRevision == activeRevision) {
                    val shift = consecutiveFailures.coerceAtMost(5)
                    consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(6)
                    (1L shl shift).coerceAtMost(30L)
                } else {
                    1L
                }
                val computed = (suggestedSeconds ?: backoff).coerceIn(1L, 86_400L)
                if (expectedRevision == activeRevision) {
                    val proposedDeadline =
                        SystemClock.elapsedRealtime() + computed * 1_000L
                    retryDeadlineMs = maxOf(retryDeadlineMs, proposedDeadline)
                }
                computed
            }
            return ArtworkLookupOutcome.TemporaryFailure(retrySeconds)
        }

        fun reset(newRevision: Long) {
            synchronized(guard) {
                // Clearing results must not bypass spacing after a real request.
                retryDeadlineMs = 0L
                consecutiveFailures = 0
                activeRevision = newRevision
            }
        }
    }

    private object CandidateVerification {
        private val creditSeparator = Regex("""\s+&\s+""")

        fun match(
            artist: String,
            track: String,
            supplied: RecordingMeta,
            omittedCovers: Set<String>
        ): RecordingMeta? {
            val address = secureUrl(supplied.coverUrl) ?: return null
            if (address in omittedCovers) return null

            val namedTrack = supplied.recordingTitle?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val namedArtist = supplied.artistCredit?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null

            if (!CatalogSearchTerms.sameRecordingTitle(track, namedTrack)) {
                return null
            }

            val wholeCreditMatches =
                CatalogSearchTerms.sameArtistCredits(artist, listOf(namedArtist))
            if (!wholeCreditMatches &&
                !CatalogSearchTerms.sameArtistCredits(
                    artist,
                    namedArtist.split(creditSeparator)
                )
            ) {
                return null
            }

            return supplied.copy(
                coverUrl = address,
                recordingTitle = namedTrack,
                artistCredit = namedArtist
            )
        }

        fun matchFuzzy(
            artist: String,
            track: String,
            supplied: RecordingMeta,
            omittedCovers: Set<String>
        ): RecordingMeta? {
            val address = secureUrl(supplied.coverUrl) ?: return null
            if (address in omittedCovers) return null

            val namedTrack = supplied.recordingTitle?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val namedArtist = supplied.artistCredit?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null

            if (!CatalogSearchTerms.fuzzyRecordingTitleMatch(track, namedTrack)) {
                return null
            }
            if (!CatalogSearchTerms.fuzzyArtistMatch(artist, listOf(namedArtist)) &&
                !CatalogSearchTerms.fuzzyArtistMatch(artist, namedArtist.split(creditSeparator))
            ) {
                return null
            }

            return supplied.copy(
                coverUrl = address,
                recordingTitle = namedTrack,
                artistCredit = namedArtist
            )
        }

        fun probe(address: String): Boolean {
            try {
                return SafeHttp.headExists(address, USER_AGENT)
            } catch (headFailure: SafeHttp.HttpStatusException) {
                if (headFailure.statusCode in setOf(404, 410)) return false
                if (headFailure.statusCode != 405) throw headFailure
            }

            return try {
                SafeHttp.getBytes(address, MAX_PROBE_BYTES, USER_AGENT).isNotEmpty()
            } catch (downloadFailure: SafeHttp.HttpStatusException) {
                if (downloadFailure.statusCode in setOf(404, 410)) return false
                throw downloadFailure
            }
        }

        fun secureUrl(raw: String?): String? {
            val address = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val parsed = try {
                URI(address)
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: URISyntaxException) {
                return null
            }

            if (!parsed.scheme.equals("https", ignoreCase = true)) return null
            if (parsed.host.isNullOrBlank()) return null
            if (parsed.rawUserInfo != null || parsed.rawFragment != null) {
                return null
            }
            if (parsed.port != -1 && parsed.port !in 1..65535) return null
            return address
        }
    }
}
