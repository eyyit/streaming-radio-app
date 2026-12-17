package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyHeaders
import androidx.media3.extractor.metadata.icy.IcyInfo
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(UnstableApi::class)
internal class StreamMetadataCoordinator(
    private val context: Context,
    private val prefs: AppPreferences,
    private val scope: CoroutineScope,
    private val engine: () -> ExoPlayer,
    private val activeChannel: () -> RadioStation?,
    private val composer: () -> SessionMetadataComposer,
    private val collectionLabel: () -> String,
    private val hideTrackArtwork: () -> Boolean,
    private val readArtworkUri: () -> String?,
    private val writeArtworkUri: (String?) -> Unit,
    private val isAndroidAuto: () -> Boolean = { false }
) {
    private data class ArtworkOwner(
        val generation: Long,
        val channel: String,
        val announcement: ProgramAnnouncement
    )

    private data class ArtworkRequest(
        val owner: ArtworkOwner,
        val performer: String?,
        val title: String?,
        val broadcasterUrl: String?
    )

    private val playerLooper = engine().applicationLooper
    private val playerDispatcher =
        Handler(playerLooper).asCoroutineDispatcher("stream-metadata")
    private val streamImages = StreamArtworkState()
    private val skippedImages = LinkedHashSet<String>()

    private var selectedChannel = LivePlaybackHub.snapshot().activeChannelId
    private var selectedAudio: Format? = null
    private var metadataInterval: Int? = null
    private var advertisedBitrate: Int? = null
    private var displayedImageUrl: String? = null
    private var explicitMidSongArtworkClear = false
    private var artworkJob: Job? = null
    private var subtitleFlashText: String? = null
    private var subtitleFlashJob: Job? = null
    private var generation = 0L
    private var closed = false

    fun accept(metadata: Metadata) {
        checkPlayerThread()
        if (closed || !selectionIsCurrent()) return

        readIcyHeaders(metadata)
        for (index in 0 until metadata.length()) {
            val entry = metadata[index] as? IcyInfo ?: continue
            parseIcyEntry(entry)?.let(::applyAnnouncement)
        }
        HlsStreamsMetadataParser.parse(metadata)?.let(::applyAnnouncement)
    }

    fun tracksChanged(tracks: Tracks) {
        checkPlayerThread()
        if (closed || !selectionIsCurrent()) return

        selectedAudio = selectedAudioFormat(tracks)
        selectedAudio?.metadata?.let(::readIcyHeaders)
        updateAudioSpecs()
        render()
    }

    fun stationChanged(channelId: String?) {
        checkPlayerThread()
        if (closed) return

        val changed = selectedChannel != channelId ||
            LivePlaybackHub.snapshot().activeChannelId != channelId
        if (changed) clearChannelState(channelId)

        LivePlaybackHub.dispatch(PlaybackSignal.ChannelSelected(channelId))
        if (changed) setArtwork(null)
        render(force = changed)
    }

    fun artworkPreferenceChanged() {
        checkPlayerThread()
        if (closed || !selectionIsCurrent()) return

        cancelArtwork()
        displayedImageUrl = null
        setArtwork(null)
        render(force = true)
        if (artworkIsEnabled()) requestArtwork()
    }

    fun refreshArtwork(): Boolean {
        checkPlayerThread()
        if (closed || !selectionIsCurrent() || !artworkIsEnabled()) return false

        val snapshot = LivePlaybackHub.snapshot()
        val announcement = snapshot.announcement ?: return false
        if (!announcement.isMusicTrack) {
            // A program image has no catalog alternative to exclude in favor of.
            return requestArtwork()
        }

        displayedImageUrl?.let(skippedImages::add)
        snapshot.recordingMeta?.coverUrl?.let(skippedImages::add)
        streamImages.urlFor(announcement.rawText)?.let(skippedImages::add)
        boundSkippedImages()
        return requestArtwork(skippedImages.toSet())
    }

    fun flashSubtitle(message: String, durationMs: Long = 2_500L) {
        checkPlayerThread()
        if (closed) return
        subtitleFlashJob?.cancel()
        subtitleFlashText = message
        render(force = true)
        subtitleFlashJob = scope.launch(playerDispatcher) {
            delay(durationMs)
            subtitleFlashText = null
            subtitleFlashJob = null
            render(force = true)
        }
    }

    fun render(
        overrideAnnouncement: ProgramAnnouncement? = null,
        force: Boolean = false
    ) {
        checkPlayerThread()
        if (closed) return

        val station = activeChannel() ?: return
        val snapshot = LivePlaybackHub.snapshot()
        if (station.channelId != selectedChannel ||
            station.channelId != snapshot.activeChannelId
        ) return

        val player = engine()
        val item = player.currentMediaItem ?: return
        if (item.mediaId != station.sessionItemId &&
            RadioStation.parseChannelId(item.mediaId) != station.channelId
        ) return

        val index = player.currentMediaItemIndex
        if (index < 0) return

        val announcement = overrideAnnouncement ?: snapshot.announcement
        val matchesAnnouncement = announcement == snapshot.announcement
        val recording = snapshot.recordingMeta.takeIf { matchesAnnouncement }
        val artwork = snapshot.artworkUri
            ?.takeIf { matchesAnnouncement && artworkIsEnabled() }
            ?.let(Uri::parse)
        val baseMetadata = composer().composeNowPlayingMetadata(
            station = station,
            announcement = announcement,
            recordingMeta = recording,
            audioSpecs = snapshot.audioSpecs,
            trackArtworkUri = artwork,
            collectionName = collectionLabel(),
            diagnosticMode = BuildConfig.DEBUG,
            artworkLoading = matchesAnnouncement &&
                snapshot.artworkBusy && artworkIsEnabled(),
            androidAuto = isAndroidAuto()
        )
        val flash = subtitleFlashText
        val metadata = if (flash != null) {
            baseMetadata.buildUpon().setSubtitle(flash).build()
        } else {
            baseMetadata
        }
        val mediaId = sessionMediaId(station, announcement, metadata, artwork)
        if (!force && item.mediaId == mediaId && item.mediaMetadata == metadata) return

        // Preserve the playing source while replacing its presentation.
        player.replaceMediaItem(
            index,
            item.buildUpon()
                .setMediaId(mediaId)
                .setMediaMetadata(metadata)
                .build()
        )
    }

    fun close() {
        checkPlayerThread()
        if (closed) return

        cancelArtwork()
        subtitleFlashJob?.cancel()
        subtitleFlashJob = null
        subtitleFlashText = null
        closed = true
        streamImages.clear()
        skippedImages.clear()
    }

    private fun clearChannelState(channel: String?) {
        cancelArtwork()
        subtitleFlashJob?.cancel()
        subtitleFlashJob = null
        subtitleFlashText = null
        selectedChannel = channel
        selectedAudio = null
        metadataInterval = null
        advertisedBitrate = null
        displayedImageUrl = null
        explicitMidSongArtworkClear = false
        skippedImages.clear()
        streamImages.clear()
    }

    private fun applyAnnouncement(update: IcyArtworkParser.Update) {
        val previous = LivePlaybackHub.snapshot().announcement
        // Null denotes absent or malformed input; only a supplied string can clear.
        val hasTitle = update.hasTitle && update.title != null
        val parsed = if (hasTitle) ProgramAnnouncement.parse(update.title, activeChannel()?.title) else null
        val explicitTitleClear = hasTitle && parsed?.rawText?.isEmpty() == true
        val suppliedImage = if (update.hasArtwork) {
            parseBroadcastImage(update.artworkUrl)
        } else {
            null
        }
        val artworkChanged = streamImages.update(
            IcyArtworkParser.Update(
                title = if (hasTitle) parsed?.rawText else null,
                artworkUrl = suppliedImage,
                hasTitle = hasTitle,
                hasArtwork = update.hasArtwork && suppliedImage != null
            )
        )
        val announcement = if (hasTitle) {
            parsed?.takeUnless { it.isSignalingToken }
        } else {
            previous
        }
        val trackChanged = announcement != previous
        if (!trackChanged && !artworkChanged && !explicitTitleClear) return

        cancelArtwork()
        displayedImageUrl = null
        if (trackChanged || explicitTitleClear) {
            explicitMidSongArtworkClear = false
            skippedImages.clear()
            LivePlaybackHub.dispatch(PlaybackSignal.AnnouncementReceived(announcement))
            LivePlaybackHub.dispatch(PlaybackSignal.RecordingMetaUpdated(null))
        } else if (announcement != null && streamImages.isExplicitlyClearedFor(announcement.rawText)) {
            explicitMidSongArtworkClear = true
        }

        setArtwork(null)
        render()
        if (announcement != null && artworkIsEnabled()) requestArtwork()
    }

    private fun selectedAudioFormat(tracks: Tracks): Format? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            val selected = (0 until group.length).firstOrNull(group::isTrackSelected)
            if (selected != null) return group.getTrackFormat(selected)
        }
        return null
    }

    private fun readIcyHeaders(metadata: Metadata) {
        var changed = false
        for (index in 0 until metadata.length()) {
            val header = metadata[index] as? IcyHeaders ?: continue
            val interval = header.metadataInterval.takeIf { it > 0 }
            val bitrate = header.bitrate.takeIf { it > 0 }
            if (interval == metadataInterval && bitrate == advertisedBitrate) continue

            metadataInterval = interval
            advertisedBitrate = bitrate
            changed = true
        }
        if (!changed) return

        LivePlaybackHub.dispatch(
            PlaybackSignal.IcyTimingUpdated(metadataInterval, advertisedBitrate)
        )
        updateAudioSpecs()
        render()
    }

    private fun updateAudioSpecs() {
        val format = engine().audioFormat ?: selectedAudio
        val kilobits = advertisedBitrate?.let { (it / 1_000).coerceAtLeast(1) }
        val specs = format?.let { DecodedAudioSpecs.fromExoFormat(it, kilobits) }
        LivePlaybackHub.dispatch(PlaybackSignal.AudioSpecsUpdated(specs))
    }

    private fun requestArtwork(excludedUrls: Set<String> = emptySet()): Boolean {
        if (closed || !scope.isActive || !selectionIsCurrent() || !artworkIsEnabled()) {
            return false
        }

        val announcement = LivePlaybackHub.snapshot().announcement ?: return false
        val suppressCatalogForClear = explicitMidSongArtworkClear ||
            (!announcement.isMusicTrack && streamImages.isExplicitlyClearedFor(announcement.rawText))
        if (suppressCatalogForClear) return false
        val channel = selectedChannel ?: return false
        val broadcasterUrl = streamImages.urlFor(announcement.rawText)
            ?.let(::validatedBroadcastUrl)
            ?.takeUnless { it in excludedUrls }
        val performer = announcement.performer
            ?.takeIf { announcement.isMusicTrack && it.isNotBlank() }
        val title = announcement.trackTitle
            ?.takeIf { announcement.isMusicTrack && it.isNotBlank() }

        // Broadcaster program images do not require an artist/song classification.
        // With neither a usable image nor a catalog query, there is no busy work.
        if (broadcasterUrl == null && (performer == null || title == null)) return false
        val exclusions = excludedUrls.toMutableSet()

        cancelArtwork()
        val request = ArtworkRequest(
            owner = ArtworkOwner(generation, channel, announcement),
            performer = performer,
            title = title,
            broadcasterUrl = broadcasterUrl
        )

        // Publish ownership before rendering or starting work can deliver callbacks.
        val job = scope.launch(playerDispatcher, start = CoroutineStart.LAZY) {
            resolveArtwork(request, exclusions)
        }
        artworkJob = job
        LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(true))
        render()
        job.start()
        return true
    }

    private suspend fun resolveArtwork(
        request: ArtworkRequest,
        exclusions: MutableSet<String>
    ) {
        try {
            if (!requestIsCurrent(request.owner)) return

            var hasBroadcastImage = false
            val address = request.broadcasterUrl
            if (address != null && address !in exclusions) {
                val image = try {
                    fetchBroadcastArtwork(address)
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
                if (!requestIsCurrent(request.owner)) return

                if (image == null) {
                    exclusions.add(address)
                } else {
                    showDownloadedArtwork(address, image)
                    hasBroadcastImage = true
                }
            }
            resolveCatalog(request, exclusions, hasBroadcastImage)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // Keep any artwork already published before the lookup failed.
        } catch (_: SecurityException) {
            // Unavailable image storage must not interrupt audio.
        } finally {
            finishArtwork(request.owner)
        }
    }

    private suspend fun fetchBroadcastArtwork(address: String): Uri? =
        TrackArtworkStore.fetch(
            context,
            address,
            currentTrack = true,
            allowedHosts = StreamArtworkPolicy.allowedHosts
        )

    private suspend fun fetchCatalogArtwork(address: String): Uri? =
        TrackArtworkStore.fetch(context, address, currentTrack = true)

    private suspend fun resolveCatalog(
        request: ArtworkRequest,
        exclusions: MutableSet<String>,
        hasBroadcastImage: Boolean
    ) {
        val performer = request.performer ?: return
        val title = request.title ?: return
        var temporaryFailures = 0
        var attemptedCovers = 0

        while (attemptedCovers < CATALOG_COVER_LIMIT) {
            if (!requestIsCurrent(request.owner)) return
            val result = TrackArtworkResolver.lookupRecording(
                performer,
                title,
                exclusions
            )
            if (!requestIsCurrent(request.owner)) return

            when (result) {
                TrackArtworkResolver.ArtworkLookupOutcome.NotFound -> return

                is TrackArtworkResolver.ArtworkLookupOutcome.TemporaryFailure -> {
                    if (temporaryFailures >= TEMPORARY_RETRY_LIMIT) return
                    temporaryFailures++
                    val seconds = (result.retryAfterSeconds ?: 30L).coerceIn(1L, 86_400L)
                    delay(seconds * 1_000L)
                }

                is TrackArtworkResolver.ArtworkLookupOutcome.Found -> {
                    val recording = TrackArtworkResolver.acceptLookupCandidate(
                        performer,
                        title,
                        result.meta,
                        exclusions
                    ) ?: return

                    LivePlaybackHub.dispatch(PlaybackSignal.RecordingMetaUpdated(recording))
                    render()

                    // Catalog descriptions still accompany a broadcaster's image.
                    if (hasBroadcastImage) return
                    val address = recording.coverUrl ?: return
                    attemptedCovers++
                    val image = fetchCatalogArtwork(address)
                    if (!requestIsCurrent(request.owner)) return

                    if (image != null) {
                        showDownloadedArtwork(address, image)
                        return
                    }
                    exclusions.add(address)
                }
            }
        }
    }

    private fun showDownloadedArtwork(address: String, image: Uri) {
        displayedImageUrl = address
        setArtwork(image.toString())
        render()
    }

    private suspend fun requestIsCurrent(owner: ArtworkOwner): Boolean {
        currentCoroutineContext().ensureActive()
        val snapshot = LivePlaybackHub.snapshot()
        return !closed &&
            owner.generation == generation &&
            owner.channel == selectedChannel &&
            owner.channel == activeChannel()?.channelId &&
            owner.channel == snapshot.activeChannelId &&
            owner.announcement == snapshot.announcement &&
            artworkIsEnabled()
    }

    private fun finishArtwork(owner: ArtworkOwner) {
        if (closed ||
            owner.generation != generation ||
            owner.channel != selectedChannel ||
            owner.channel != LivePlaybackHub.snapshot().activeChannelId
        ) return

        artworkJob = null
        LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(false))
        render()
    }

    private fun cancelArtwork() {
        generation++
        artworkJob?.cancel()
        artworkJob = null
        if (LivePlaybackHub.snapshot().activeChannelId == selectedChannel) {
            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkLoadingChanged(false))
        }
    }

    private fun selectionIsCurrent(): Boolean {
        val channel = selectedChannel ?: return false
        return activeChannel()?.channelId == channel &&
            LivePlaybackHub.snapshot().activeChannelId == channel
    }

    private fun artworkIsEnabled(): Boolean =
        prefs.onlineArtworkEnabled && !hideTrackArtwork()

    private fun setArtwork(uri: String?) {
        if (readArtworkUri() != uri) writeArtworkUri(uri)
        LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(uri))
    }

    private fun boundSkippedImages() {
        val oldestFirst = skippedImages.iterator()
        while (skippedImages.size > REFRESH_HISTORY_LIMIT) {
            oldestFirst.next()
            oldestFirst.remove()
        }
    }

    private fun parseIcyEntry(info: IcyInfo): IcyArtworkParser.Update? {
        val text = info.rawMetadata
            .takeIf { it.size <= METADATA_BYTE_LIMIT }
            ?.toString(Charsets.UTF_8)
            ?.trimEnd('\u0000')
        val fields = text?.let(::readIcyFields).orEmpty()

        val title = if (fields.containsKey("streamtitle")) {
            // A single, syntactically valid empty field is an explicit clear.
            fields["streamtitle"]?.singleOrNull()
        } else {
            info.title
                ?.takeIf { it.length <= METADATA_BYTE_LIMIT }
                ?.trim()
                ?.takeIf {
                    it.isNotEmpty() &&
                        it.toByteArray(Charsets.UTF_8).size <= METADATA_BYTE_LIMIT
                }
        }
        val parsedImage = parseBroadcastImage(
            fields["streamartwork"]?.singleOrNull()
        )
        if (title == null && parsedImage == null) return null

        return IcyArtworkParser.Update(
            title = title,
            artworkUrl = parsedImage,
            hasTitle = title != null,
            hasArtwork = parsedImage != null
        )
    }

    /**
     * Retain malformed and duplicate fields as null/extra entries so they cannot
     * become explicit clears. Reading complete quoted fields also prevents tag-like
     * text inside a title or StreamUrl from being interpreted as artwork.
     */
    private fun readIcyFields(text: String): Map<String, List<String?>> {
        val fields = mutableMapOf<String, MutableList<String?>>()
        var position = 0

        fun skipThroughDelimiter() {
            val delimiter = text.indexOf(';', position)
            position = if (delimiter < 0) text.length else delimiter + 1
        }

        fun afterWhitespace(start: Int): Int {
            var next = start
            while (next < text.length && text[next].isWhitespace()) next++
            return next
        }

        while (position < text.length) {
            while (position < text.length &&
                (text[position] == ';' || text[position].isWhitespace())
            ) {
                position++
            }
            if (position == text.length) break

            val nameStart = position
            while (position < text.length &&
                (text[position].isLetterOrDigit() || text[position] == '_')
            ) {
                position++
            }
            val name = text.substring(nameStart, position).lowercase(Locale.ROOT)
            position = afterWhitespace(position)
            if (name.isEmpty() || position == text.length || text[position] != '=') {
                skipThroughDelimiter()
                continue
            }

            position = afterWhitespace(position + 1)
            var value: String? = null
            if (position < text.length &&
                (text[position] == '\'' || text[position] == '"')
            ) {
                val quote = text[position++]
                val valueStart = position
                while (position < text.length) {
                    if (text[position] == quote) {
                        val following = afterWhitespace(position + 1)
                        if (following == text.length || text[following] == ';') {
                            value = text.substring(valueStart, position).trim()
                            position = following
                            break
                        }
                    }
                    position++
                }
            } else {
                skipThroughDelimiter()
            }

            if (name == "streamtitle" || name == "streamartwork") {
                fields.getOrPut(name) { mutableListOf() }.add(value)
            }
        }
        return fields
    }

    private fun parseBroadcastImage(value: String?): String? {
        val address = value?.trim() ?: return null
        if (address.isEmpty()) return ""
        if (address.length > ARTWORK_ADDRESS_BYTE_LIMIT ||
            address.toByteArray(Charsets.UTF_8).size > ARTWORK_ADDRESS_BYTE_LIMIT
        ) return null
        return validatedBroadcastUrl(address)
    }

    private fun validatedBroadcastUrl(address: String): String? {
        return try {
            SafeHttp.checkedUrl(
                address.trim(),
                allowHttp = false,
                allowedHosts = StreamArtworkPolicy.allowedHosts
            ).toExternalForm()
        } catch (_: IOException) {
            null
        }
    }

    private fun sessionMediaId(
        station: RadioStation,
        announcement: ProgramAnnouncement?,
        metadata: androidx.media3.common.MediaMetadata,
        artwork: Uri?
    ): String {
        val fingerprintSource = if (BuildConfig.IS_AUTOMOTIVE) {
            artwork?.toString() ?: return station.sessionItemId
        } else if (isAndroidAuto()) {
            "${metadata.title ?: ""}\u0000${metadata.subtitle ?: ""}\u0000" +
                "${metadata.artist ?: ""}\u0000${metadata.albumTitle ?: ""}\u0000" +
                "${artwork?.toString().orEmpty()}"
        } else {
            if (announcement == null && artwork == null) return station.sessionItemId
            "${metadata.title ?: ""}\u0000${metadata.artist ?: ""}\u0000" +
                "${metadata.albumTitle ?: ""}\u0000${artwork?.toString().orEmpty()}"
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(fingerprintSource.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
        return RadioStation.artworkTaggedMediaId(station.sessionItemId, digest)
    }

    private fun checkPlayerThread() {
        check(Looper.myLooper() == playerLooper) {
            "Stream metadata must be updated on the player application thread"
        }
    }

    private companion object {
        const val METADATA_BYTE_LIMIT = 4_080
        const val ARTWORK_ADDRESS_BYTE_LIMIT = 2_048
        const val REFRESH_HISTORY_LIMIT = 64
        const val CATALOG_COVER_LIMIT = 3
        const val TEMPORARY_RETRY_LIMIT = 2
    }
}
