package com.impostorlabs.streamingradio.phone

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.TrackArtworkResolver
import com.impostorlabs.streamingradio.playback.IcyArtworkParser
import com.impostorlabs.streamingradio.playback.ProgramAnnouncement
import com.impostorlabs.streamingradio.playback.StreamArtworkPolicy
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Samples stream metadata while Cast owns playback and the local player is paused.
 * Each Cast session publishes its own immutable metadata, independent of local playback.
 */
internal class PhoneCastMetadataPoller(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onMetadataUpdated: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val fetchDeadlineMs: Long = TOTAL_DEADLINE_MS,
    private val isOnlineArtworkEnabled: () -> Boolean = { AppPreferences(context).onlineArtworkEnabled },
    private val fetchSample: (String, FetchGuard) -> IcySample? =
        { url, guard -> fetchIcySample(url, guard, fetchDeadlineMs) },
    private val lookupCoverArt: suspend (String, String) -> TrackArtworkResolver.ArtworkLookupOutcome =
        { artist, song -> TrackArtworkResolver.lookupRecording(artist, song) }
) {
    /** Cancels a session's current request and disconnects its owned connection. */
    internal class FetchGuard {
        private val cancelled = AtomicBoolean(false)
        private val noIcyMetadata = AtomicBoolean(false)

        fun markNoIcyMetadata() { noIcyMetadata.set(true) }
        fun hasNoIcyMetadata(): Boolean = noIcyMetadata.get()
        private val ownedConnection = AtomicReference<HttpURLConnection?>()
        private val currentRequest = AtomicReference<FetchGuard?>()

        fun isCancelled(): Boolean = cancelled.get()

        fun attachChild(child: FetchGuard?): Boolean {
            if (cancelled.get()) {
                child?.cancel()
                return false
            }
            val previousRequest = currentRequest.getAndSet(child)
            if (previousRequest !== child) previousRequest?.cancel()
            if (cancelled.get()) {
                currentRequest.getAndSet(null)?.cancel()
                child?.cancel()
                return false
            }
            return true
        }

        fun register(conn: HttpURLConnection): Boolean {
            if (cancelled.get()) {
                runCatching { conn.disconnect() }
                return false
            }
            ownedConnection.set(conn)
            if (cancelled.get()) {
                ownedConnection.compareAndSet(conn, null)
                runCatching { conn.disconnect() }
                return false
            }
            return true
        }

        fun unregister(conn: HttpURLConnection) {
            ownedConnection.compareAndSet(conn, null)
        }

        fun cancel() {
            cancelled.set(true)
            currentRequest.getAndSet(null)?.cancel()
            ownedConnection.getAndSet(null)?.let { conn ->
                runCatching { conn.disconnect() }
            }
        }
    }

    data class IcySample(
        val streamTitle: String?,
        val bitrateKbps: Int,
        val codec: String?,
        val streamArtworkUrl: String? = null,
        val hasStreamArtwork: Boolean = false,
        val hasStreamTitle: Boolean = streamTitle != null
    )

    data class CastPolledMetadata(
        val stationId: String,
        val streamUri: String,
        val announcement: ProgramAnnouncement? = null,
        val artworkUri: String? = null,
        val recordingMeta: TrackArtworkResolver.RecordingMeta? = null,
        val qualityLabel: String? = null,
        val artworkExplicitlyCleared: Boolean = false,
        val announcementExplicitlyCleared: Boolean = false
    )

    private data class StreamQualityPresentation(
        val encodingLabel: String?,
        val transmissionRateLabel: String?
    ) {
        fun render(): String? = when {
            encodingLabel == null -> transmissionRateLabel
            transmissionRateLabel == null -> encodingLabel
            else -> "$encodingLabel · $transmissionRateLabel"
        }

        companion object {
            fun fromSampleFields(reportedEncoding: String?, advertisedBitrateKbps: Int) =
                StreamQualityPresentation(
                    encodingLabel = reportedEncoding?.takeIf { it.isNotBlank() },
                    transmissionRateLabel = if (advertisedBitrateKbps > 0) "$advertisedBitrateKbps kbps" else null
                )
        }
    }

    private var pollingUnsupported = false
    private var fetchFailures = 0
    private val basePollDelayMs: Long get() = pollIntervalMs.coerceIn(1L, MAX_FETCH_BACKOFF_MS)

    @Suppress("DEPRECATION")
    private fun isOnline(): Boolean = try {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager?.activeNetworkInfo?.isConnected == true
    } catch (_: RuntimeException) {
        false
    }

    private fun failureDelayMs(): Long {
        fetchFailures = (fetchFailures + 1).coerceAtMost(8)
        return (basePollDelayMs * (1L shl (fetchFailures - 1))).coerceAtMost(MAX_FETCH_BACKOFF_MS)
    }

    private var pollTask: Job? = null
    private var artworkLookupJob: Job? = null
    private val artworkLookupGeneration = AtomicLong(0L)
    private var sessionGuard: FetchGuard? = null
    private var sessionKey: String? = null
    private var sessionVersion: Long = 0L
    private var announcementKey: String? = null
    private var artworkSettledFor: String? = null
    private var nextArtworkAttemptMs: Long = 0L

    @Volatile
    private var publishedMetadata: CastPolledMetadata? = null

    fun snapshotFor(stationId: String, streamUri: String?): CastPolledMetadata? {
        val snap = publishedMetadata ?: return null
        if (snap.stationId != stationId) return null
        if (!streamUri.isNullOrBlank() && snap.streamUri != streamUri) return null
        return snap
    }

    fun clearArtworkIfDisabled() {
        if (isOnlineArtworkEnabled()) return
        cancelArtworkLookup()
        artworkSettledFor = null
        nextArtworkAttemptMs = 0L
        val snap = publishedMetadata ?: return
        if (snap.artworkUri != null || snap.recordingMeta != null) {
            publishedMetadata = snap.copy(artworkUri = null, recordingMeta = null)
            onMetadataUpdated()
        }
    }

    fun sync(
        castingAndPlaying: Boolean,
        station: RadioStation?,
        streamUri: String?,
        retainMetadataWhenInactive: Boolean = false
    ) {
        if (station == null || streamUri.isNullOrBlank()) {
            stop()
            return
        }
        val key = "${station.channelId}|$streamUri"
        if (!castingAndPlaying) {
            if (retainMetadataWhenInactive && key == sessionKey) {
                cancelPolling()
                clearArtworkIfDisabled()
            } else {
                stop()
            }
            return
        }
        if (key == sessionKey && (pollTask?.isActive == true || pollingUnsupported)) {
            clearArtworkIfDisabled()
            return
        }
        if (key != sessionKey) {
            stop()
            sessionKey = key
            publishedMetadata = CastPolledMetadata(stationId = station.channelId, streamUri = streamUri)
        } else {
            cancelPolling()
            clearArtworkIfDisabled()
        }
        val gen = ++sessionVersion
        val guard = FetchGuard()
        sessionGuard = guard
        pollTask = scope.launch {
            try {
                while (isActive && sessionVersion == gen && sessionKey == key && !guard.isCancelled()) {
                    if (!isOnline()) {
                        delay(OFFLINE_CHECK_MS)
                        continue
                    }
                    var retryDelay = basePollDelayMs
                    try {
                        val requestGuard = FetchGuard()
                        if (!guard.attachChild(requestGuard)) break
                        val sample = sampleBeforeDeadline(streamUri, guard, requestGuard)
                        if (!isActive || sessionVersion != gen || sessionKey != key || guard.isCancelled()) break
                        if (sample == null) {
                            retryDelay = failureDelayMs()
                        } else {
                            fetchFailures = 0
                            // Remember this result for this station/URI, including pause/resume.
                            // A response with no interval can still contribute stream quality.
                            pollingUnsupported = requestGuard.hasNoIcyMetadata()
                            acceptSample(station, streamUri, gen, key, guard, sample)
                            if (pollingUnsupported) break
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // A metadata failure leaves receiver playback running.
                        retryDelay = failureDelayMs()
                    }
                    delay(retryDelay)
                }
            } finally {
                guard.cancel()
            }
        }
    }

    private suspend fun sampleBeforeDeadline(
        streamUri: String,
        owner: FetchGuard,
        request: FetchGuard
    ): IcySample? = coroutineScope {
        val timeout = launch {
            var remaining = fetchDeadlineMs.coerceAtLeast(1L)
            while (remaining > 0L) {
                val step = minOf(remaining, OFFLINE_CHECK_MS)
                delay(step)
                remaining -= step
                if (!isOnline()) break
            }
            request.cancel()
        }
        try {
            val sample = withContext(ioDispatcher) {
                if (request.isCancelled() || !isOnline()) null else fetchSample(streamUri, request)
            }
            sample.takeUnless { request.isCancelled() || !isOnline() }
        } finally {
            timeout.cancel()
            request.cancel()
            owner.attachChild(null)
        }
    }

    private fun updateQuality(sample: IcySample, fallback: CastPolledMetadata): Boolean {
        val presentation = StreamQualityPresentation.fromSampleFields(
            reportedEncoding = sample.codec,
            advertisedBitrateKbps = sample.bitrateKbps
        )
        val label = presentation.render() ?: return false
        val current = publishedMetadata ?: fallback
        if (label == current.qualityLabel) return false
        publishedMetadata = current.copy(qualityLabel = label)
        return true
    }

    /**
     * Cancelling this child leaves the polling coroutine alive. Register it before
     * starting so even an immediately executing dispatcher cannot hide the lookup.
     */
    private suspend fun lookupArtworkForGeneration(
        artist: String,
        song: String,
        lookupGen: Long
    ): TrackArtworkResolver.ArtworkLookupOutcome? = coroutineScope {
        if (artworkLookupGeneration.get() != lookupGen) return@coroutineScope null

        var outcome: TrackArtworkResolver.ArtworkLookupOutcome? = null
        val job = launch(start = CoroutineStart.LAZY) {
            outcome = withContext(ioDispatcher) {
                try {
                    // The preference may have changed while dispatching to IO.
                    if (!isActive || artworkLookupGeneration.get() != lookupGen ||
                        !isOnlineArtworkEnabled()
                    ) {
                        null
                    } else {
                        lookupCoverArt(artist, song)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    TrackArtworkResolver.ArtworkLookupOutcome.TemporaryFailure()
                }
            }
        }
        artworkLookupJob = job
        try {
            job.start()
            job.join()
            outcome.takeUnless {
                job.isCancelled || artworkLookupGeneration.get() != lookupGen
            }
        } finally {
            if (artworkLookupJob === job) artworkLookupJob = null
        }
    }

    private suspend fun acceptSample(
        station: RadioStation,
        streamUri: String,
        gen: Long,
        key: String,
        guard: FetchGuard,
        sample: IcySample
    ) {
        var changed = updateQuality(sample, CastPolledMetadata(station.channelId, streamUri))
        // Absence preserves the current title. An empty or signaling value is a clear.
        // Null with field presence can also represent malformed syntax, so do not clear it.
        val parsedTitle = if (sample.hasStreamTitle) {
            sample.streamTitle?.let { ProgramAnnouncement.parse(it, station.title) }
        } else null
        val titleCleared = parsedTitle?.isSignalingToken == true
        val parsedNow = parsedTitle?.takeUnless { it.isSignalingToken }
        var titleChangedOnThisSample = false
        if (titleCleared) {
            cancelArtworkLookup()
            announcementKey = null
            artworkSettledFor = null
            nextArtworkAttemptMs = 0L
            val snap = publishedMetadata ?: CastPolledMetadata(station.channelId, streamUri)
            val cleared = snap.copy(
                announcement = null,
                artworkUri = null,
                recordingMeta = null,
                artworkExplicitlyCleared = true,
                announcementExplicitlyCleared = true
            )
            if (cleared != snap) {
                publishedMetadata = cleared
                changed = true
            }
        } else if (parsedNow != null) {
            val titleKey = if (parsedNow.isMusicTrack) {
                "${parsedNow.performer.orEmpty()}|${parsedNow.trackTitle.orEmpty()}"
            } else {
                sample.streamTitle
            }
            if (titleKey != announcementKey || publishedMetadata?.announcementExplicitlyCleared == true) {
                titleChangedOnThisSample = true
                cancelArtworkLookup()
                announcementKey = titleKey
                artworkSettledFor = null
                nextArtworkAttemptMs = 0L
                publishedMetadata = (publishedMetadata ?: CastPolledMetadata(station.channelId, streamUri)).copy(
                    announcement = parsedNow,
                    artworkUri = null,
                    recordingMeta = null,
                    artworkExplicitlyCleared = false,
                    announcementExplicitlyCleared = false
                )
                changed = true
            }
        }
        // A title clear wins over artwork supplied in the same metadata block.
        if (sample.hasStreamArtwork && !titleCleared) {
            val embeddedArt = sample.streamArtworkUrl?.takeIf {
                runCatching {
                    SafeHttp.checkedUrl(it, allowHttp = false, allowedHosts = StreamArtworkPolicy.allowedHosts)
                }.isSuccess
            }
            val snap = publishedMetadata ?: CastPolledMetadata(station.channelId, streamUri)
            if (embeddedArt != null && isOnlineArtworkEnabled()) {
                cancelArtworkLookup()
                if (snap.artworkUri != embeddedArt || snap.recordingMeta != null || snap.artworkExplicitlyCleared) {
                    publishedMetadata = snap.copy(
                        artworkUri = embeddedArt,
                        recordingMeta = null,
                        artworkExplicitlyCleared = false
                    )
                    changed = true
                }
                if (announcementKey != null) artworkSettledFor = announcementKey
                nextArtworkAttemptMs = 0L
            } else if (sample.streamArtworkUrl == "") {
                // An empty StreamArtwork alongside a brand-new music track means the relay has
                // no broadcaster image for this song; allow catalog lookup (MusicBrainz/Deezer)
                // instead of permanently suppressing artwork. Mid-song empty clears still stick.
                val newMusicTrackWithoutBroadcasterArt = titleChangedOnThisSample && parsedNow?.isMusicTrack == true
                if (!newMusicTrackWithoutBroadcasterArt) {
                    cancelArtworkLookup()
                    if (snap.artworkUri != null || snap.recordingMeta != null || !snap.artworkExplicitlyCleared) {
                        publishedMetadata = snap.copy(
                            artworkUri = null,
                            recordingMeta = null,
                            artworkExplicitlyCleared = true
                        )
                        changed = true
                    }
                    if (announcementKey != null) artworkSettledFor = announcementKey
                    nextArtworkAttemptMs = 0L
                }
            }
        }

        if (!isOnlineArtworkEnabled()) {
            cancelArtworkLookup()
            val snap = publishedMetadata
            if (snap != null && (snap.artworkUri != null || snap.recordingMeta != null)) {
                publishedMetadata = snap.copy(artworkUri = null, recordingMeta = null)
                changed = true
            }
            artworkSettledFor = null
            nextArtworkAttemptMs = 0L
        }
        val activeNow = publishedMetadata?.announcement
        val activeTitleKey = announcementKey
        if (activeNow != null && activeTitleKey != null) {
            val artist = activeNow.performer?.takeIf { it.isNotBlank() }
            val song = activeNow.trackTitle?.takeIf { it.isNotBlank() }
            if (isOnline() && isOnlineArtworkEnabled() && activeNow.isMusicTrack && artist != null && song != null &&
                publishedMetadata?.artworkExplicitlyCleared != true &&
                artworkSettledFor != activeTitleKey && clockMs() >= nextArtworkAttemptMs
            ) {
                val lookupGen = artworkLookupGeneration.incrementAndGet()
                if (changed) {
                    onMetadataUpdated()
                    changed = false
                }
                // Notifications may synchronously change the session or artwork setting.
                if (artworkLookupGeneration.get() != lookupGen ||
                    sessionVersion != gen || sessionKey != key ||
                    announcementKey != activeTitleKey || guard.isCancelled()
                ) {
                    return
                }
                val lookup = lookupArtworkForGeneration(artist, song, lookupGen) ?: return
                if (artworkLookupGeneration.get() != lookupGen ||
                    sessionVersion != gen || sessionKey != key ||
                    announcementKey != activeTitleKey || guard.isCancelled()
                ) {
                    return
                }
                if (!isOnlineArtworkEnabled()) {
                    cancelArtworkLookup()
                    val snap = publishedMetadata
                    if (snap != null && (snap.artworkUri != null || snap.recordingMeta != null)) {
                        publishedMetadata = snap.copy(artworkUri = null, recordingMeta = null)
                        changed = true
                    }
                    artworkSettledFor = null
                    nextArtworkAttemptMs = 0L
                } else if (publishedMetadata?.artworkExplicitlyCleared == true) {
                    artworkSettledFor = activeTitleKey
                    nextArtworkAttemptMs = 0L
                } else {
                    when (lookup) {
                        is TrackArtworkResolver.ArtworkLookupOutcome.Found -> {
                            artworkSettledFor = activeTitleKey
                            nextArtworkAttemptMs = 0L
                            publishedMetadata = (publishedMetadata ?: CastPolledMetadata(station.channelId, streamUri)).copy(
                                artworkUri = lookup.meta.coverUrl,
                                recordingMeta = lookup.meta,
                                artworkExplicitlyCleared = false
                            )
                            changed = true
                        }
                        is TrackArtworkResolver.ArtworkLookupOutcome.NotFound -> {
                            artworkSettledFor = activeTitleKey
                            nextArtworkAttemptMs = 0L
                        }
                        is TrackArtworkResolver.ArtworkLookupOutcome.TemporaryFailure -> {
                            val retryDelayMs = ((lookup.retryAfterSeconds ?: 0L)
                                .coerceIn(0L, MAX_ARTWORK_BACKOFF_MS / 1000L) * 1000L)
                                .coerceIn(basePollDelayMs, MAX_ARTWORK_BACKOFF_MS)
                            nextArtworkAttemptMs = clockMs() + retryDelayMs
                        }
                    }
                }
            }
        }
        if (changed) onMetadataUpdated()
    }

    private fun cancelArtworkLookup() {
        // Invalidate first: cancellation can resume a suspended lookup immediately.
        artworkLookupGeneration.incrementAndGet()
        val job = artworkLookupJob
        artworkLookupJob = null
        job?.cancel()
    }

    private fun cancelPolling() {
        sessionVersion++
        cancelArtworkLookup()
        sessionGuard?.cancel()
        sessionGuard = null
        pollTask?.cancel()
        pollTask = null
    }

    fun stop() {
        cancelPolling()
        sessionKey = null
        pollingUnsupported = false
        fetchFailures = 0
        announcementKey = null
        artworkSettledFor = null
        nextArtworkAttemptMs = 0L
        publishedMetadata = null
    }

    internal companion object {
        private const val TAG = "CastMetadataPoller"
        private const val POLL_INTERVAL_MS = 20_000L
        private const val OFFLINE_CHECK_MS = 1_000L
        private const val MAX_FETCH_BACKOFF_MS = 120_000L
        private const val MAX_ARTWORK_BACKOFF_MS = 120_000L
        private const val TOTAL_DEADLINE_MS = 8_000L
        private const val MAX_METAINT_BYTES = 131_072

        private val dnsRejections = AtomicLong(0L)

        // Separate bounded daemon pool so hung artwork DNS lookups cannot starve
        // Cast ICY polling (and vice versa), with a small queue for burst polls.
        private val castDnsExecutor = ThreadPoolExecutor(
            2,
            2,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(4),
            { work -> Thread(work, "cast-icy-dns-resolver").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()
        )

        internal fun dnsRejectionCount(): Long = dnsRejections.get()

        internal data class ValidatedPollingTarget(
            val url: URL,
            val pinnedAddress: InetAddress?
        )

        /**
         * Validate the initial destination and every redirect independently of the
         * station catalog using bounded DNS resolution. Callers default to public
         * network enforcement; tests may inject [enforcePublicNetwork] or a custom
         * [resolveHost] hook to exercise the pinning path deterministically.
         */
        internal fun checkedPollingUrl(
            raw: String,
            timeoutMs: Long,
            guard: FetchGuard,
            enforcePublicNetwork: Boolean = !BuildConfig.DEBUG && !"robolectric".equals(Build.FINGERPRINT, ignoreCase = true),
            resolveHost: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
        ): ValidatedPollingTarget {
            val target = SafeHttp.checkedUrl(raw, allowHttp = true)
            if (!enforcePublicNetwork) {
                return ValidatedPollingTarget(target, null)
            }

            val hostname = target.host.removeSurrounding("[", "]")
            if (hostname.contains('%')) throw IOException("Scoped polling address denied")
            val addresses = try {
                BitmapArtworkLoader.resolveAddressesWithDeadline(
                    timeoutMs = timeoutMs,
                    isCancelled = guard::isCancelled,
                    executor = castDnsExecutor
                ) { resolveHost(hostname) }
            } catch (error: IOException) {
                if (error.message == "DNS resolver busy") {
                    val count = dnsRejections.incrementAndGet()
                    runCatching { Log.w(TAG, "Cast DNS resolver saturated (rejected=$count)") }
                }
                throw error
            }
            val pinnedAddress = BitmapArtworkLoader.selectPinnedAddress(addresses)
                ?: throw IOException("Non-public polling address denied")
            return ValidatedPollingTarget(target, pinnedAddress)
        }

        private fun openValidatedConnection(
            target: ValidatedPollingTarget,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): HttpURLConnection {
            val pinned = target.pinnedAddress
            if (pinned != null) {
                return BitmapArtworkLoader.openPinnedHttpConnection(
                    destination = target.url,
                    address = pinned,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs
                )
            }
            return (target.url.openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
            }
        }

        internal fun fetchIcySample(
            url: String,
            guard: FetchGuard = FetchGuard(),
            deadlineMs: Long = TOTAL_DEADLINE_MS,
            enforcePublicNetwork: Boolean = !BuildConfig.DEBUG && !"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)
        ): IcySample? {
            if (guard.isCancelled()) return null
            val deadlineNs = System.nanoTime() + deadlineMs.coerceIn(1L, 60_000L) * 1_000_000L
            val initialRemainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            var target = runCatching {
                checkedPollingUrl(url, initialRemainingMs, guard, enforcePublicNetwork)
            }.getOrNull() ?: return null
            val redirects = setOf(301, 302, 303, 307, 308)
            var followed = 0
            while (true) {
                if (guard.isCancelled()) return null
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) return null
                val conn = try {
                    val hopConnectTimeout = minOf(remainingMs, 4_000)
                    openValidatedConnection(target, hopConnectTimeout, remainingMs).apply {
                        requestMethod = "GET"
                        setRequestProperty("Icy-MetaData", "1")
                        setRequestProperty("Accept-Encoding", "identity")
                        setRequestProperty("User-Agent", StationCatalog.HTTP_AGENT)
                    }
                } catch (_: Throwable) {
                    return null
                }
                if (!guard.register(conn)) return null
                try {
                    val code = conn.responseCode
                    if (guard.isCancelled()) return null
                    if (code in redirects) {
                        if (followed++ >= 5) return null
                        val location = conn.getHeaderField("Location") ?: return null
                        val redirectRemainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L)
                            .coerceAtLeast(0L)
                        target = runCatching {
                            val redirected = SafeHttp.redirectTarget(target.url, location, allowHttp = true)
                            checkedPollingUrl(
                                redirected.toExternalForm(),
                                redirectRemainingMs,
                                guard,
                                enforcePublicNetwork
                            )
                        }.getOrNull() ?: return null
                        continue
                    }
                    if (code !in 200..299) return null
                    val advertisedBitrateKbps = conn.getHeaderField("icy-br")
                        ?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
                    val reportedEncoding = codecFromContentType(conn.contentType)
                    val intervalHeader = conn.getHeaderField("icy-metaint")
                    val audioBytesBetweenMetadata = intervalHeader?.trim()?.toIntOrNull()
                    val metadataUpdate = if (intervalHeader == null) {
                        guard.markNoIcyMetadata()
                        null
                    } else {
                        if (audioBytesBetweenMetadata == null ||
                            audioBytesBetweenMetadata !in 1..MAX_METAINT_BYTES) return null
                        conn.inputStream.use { input ->
                            readFirstIcyBlock(input, audioBytesBetweenMetadata, deadlineNs, guard)
                        }
                    }
                    return IcySample(
                        streamTitle = metadataUpdate?.title,
                        bitrateKbps = advertisedBitrateKbps,
                        codec = reportedEncoding,
                        streamArtworkUrl = metadataUpdate?.artworkUrl,
                        hasStreamArtwork = metadataUpdate?.hasArtwork == true,
                        hasStreamTitle = metadataUpdate?.hasTitle == true
                    )
                } catch (_: Throwable) {
                    return null
                } finally {
                    guard.unregister(conn)
                    runCatching { conn.disconnect() }
                }
            }
        }

        internal fun readFirstIcyTitle(
            input: InputStream,
            metaint: Int,
            deadlineNs: Long = Long.MAX_VALUE
        ): String? = readFirstIcyBlock(input, metaint, deadlineNs)?.title?.takeIf { it.isNotBlank() }

        internal fun readFirstIcyBlock(
            input: InputStream,
            metaint: Int,
            deadlineNs: Long = Long.MAX_VALUE,
            guard: FetchGuard? = null
        ): IcyArtworkParser.Update? {
            if (metaint !in 1..MAX_METAINT_BYTES) throw IOException("Invalid ICY interval")
            var remaining = metaint
            val buf = ByteArray(4096)
            while (remaining > 0) {
                if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                    throw IOException("ICY deadline exceeded")
                }
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) throw IOException("Truncated ICY audio block")
                remaining -= n
            }
            if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                throw IOException("ICY deadline exceeded")
            }
            val lengthByte = input.read()
            if (lengthByte < 0) throw IOException("Missing ICY block length")
            if (lengthByte == 0) return null
            val metaLen = lengthByte * 16
            if (metaLen > 4096) return null
            val metaBuf = ByteArray(metaLen)
            var offset = 0
            while (offset < metaLen) {
                if (guard?.isCancelled() == true || System.nanoTime() >= deadlineNs) {
                    throw IOException("ICY deadline exceeded")
                }
                val n = input.read(metaBuf, offset, metaLen - offset)
                if (n <= 0) throw IOException("Truncated ICY metadata block")
                offset += n
            }
            val decoded = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(metaBuf, 0, offset)).toString()
            } catch (_: CharacterCodingException) {
                String(metaBuf, 0, offset, Charsets.ISO_8859_1)
            }
            val raw = decoded.trimEnd('\u0000')
            return IcyArtworkParser.parse(raw)
        }

        internal fun parseStreamTitle(raw: String): String? =
            IcyArtworkParser.parse(raw).title?.takeIf { it.isNotBlank() }

        internal fun codecFromContentType(contentType: String?): String? {
            val mimeType = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (mimeType) {
                "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> "HLS"
                "audio/mpeg", "audio/mp3" -> "MP3"
                "audio/aacp" -> "AAC+"
                "audio/aac", "audio/x-aac" -> "AAC"
                "audio/mp4", "video/mp4" -> "MP4"
                "audio/flac", "audio/x-flac" -> "FLAC"
                "audio/ogg", "application/ogg" -> "OGG"
                "audio/opus" -> "Opus"
                else -> when {
                    "mpegurl" in mimeType -> "HLS"
                    "aacp" in mimeType -> "AAC+"
                    "aac" in mimeType -> "AAC"
                    "mp3" in mimeType -> "MP3"
                    "flac" in mimeType -> "FLAC"
                    "opus" in mimeType -> "Opus"
                    "ogg" in mimeType -> "OGG"
                    else -> null
                }
            }
        }

        internal fun formatQuality(codec: String?, bitrateKbps: Int): String? =
            StreamQualityPresentation.fromSampleFields(
                reportedEncoding = codec,
                advertisedBitrateKbps = bitrateKbps
            ).render()
    }
}
