/*
 * Copyright Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import java.util.Locale

private const val COMPONENT_SEPARATOR = " · "

private val whitespacePattern = Regex("""[\s\p{Z}]+""")

private fun normalizeText(value: String?): String =
    whitespacePattern.replace(value.orEmpty(), " ").trim()

private fun visibleReleaseYear(year: Int?, showReleaseYear: Boolean): Int? =
    year?.takeIf { showReleaseYear && it in 1900..2100 }

private fun joinDescription(vararg components: String): String =
    components
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(COMPONENT_SEPARATOR)

private fun selectedTrackTitle(
    announcement: ProgramAnnouncement,
    meta: TrackArtworkResolver.RecordingMeta?
): String =
    normalizeText(meta?.recordingTitle)
        .ifBlank { normalizeText(announcement.trackTitle) }

private fun selectedTrackPerformer(
    announcement: ProgramAnnouncement,
    meta: TrackArtworkResolver.RecordingMeta?
): String =
    normalizeText(meta?.artistCredit)
        .ifBlank { normalizeText(announcement.performer) }

data class ProgramAnnouncement(
    val rawText: String,
    val performer: String? = null,
    val trackTitle: String? = null,
    val isCommercial: Boolean = false,
    val isStationBanner: Boolean = false,
    val isSignalingToken: Boolean = false
) {
    val isMusicTrack: Boolean
        get() =
            !isSignalingToken &&
                !isCommercial &&
                !isStationBanner &&
                !performer.isNullOrBlank() &&
                !trackTitle.isNullOrBlank()

    companion object {
        private val signalingTexts = setOf(
            "",
            "-",
            "...",
            "…",
            "unknown",
            "live",
            "stream",
            "now playing info goes here"
        )

        private val addressPattern = Regex(
            """^(?:(?:https?://|www\.)\S+|(?:[a-z0-9-]+\.)+[a-z]{2,}(?:/\S*)?)$""",
            RegexOption.IGNORE_CASE
        )

        private val controlTokenPattern = Regex(
            """^(?:0x[0-9a-f]{1,16}|[0-9]{1,16}|[0-9a-f]{6,16})$""",
            RegexOption.IGNORE_CASE
        )

        private val commercialPattern = Regex(
            """\b(?:commercial|advertisement|ad\s+break|spot|sponsored\s+by|promo)\b""",
            RegexOption.IGNORE_CASE
        )

        private val dashDividerPattern = Regex("""\s+[-–—]\s+""")
        private val altDividerPattern = Regex("""\s+[|/]\s+""")

        fun parse(raw: String?, stationName: String? = null): ProgramAnnouncement {
            val text = normalizeText(raw)

            if (isSignalingText(text)) {
                return ProgramAnnouncement(
                    rawText = text,
                    isSignalingToken = true
                )
            }

            if (commercialPattern.containsMatchIn(text)) {
                return ProgramAnnouncement(
                    rawText = text,
                    isCommercial = true
                )
            }

            val normalizedStation = normalizeText(stationName)
            if (normalizedStation.isNotEmpty() && text.equals(normalizedStation, ignoreCase = true)) {
                return ProgramAnnouncement(
                    rawText = text,
                    isStationBanner = true
                )
            }

            val divider = dashDividerPattern.find(text) ?: altDividerPattern.find(text)
            if (divider != null) {
                val performer = text.substring(0, divider.range.first).trim()
                val title = text.substring(divider.range.last + 1).trim()

                if (normalizedStation.isNotEmpty() &&
                    performer.equals(normalizedStation, ignoreCase = true)
                ) {
                    return ProgramAnnouncement(
                        rawText = text,
                        isStationBanner = true
                    )
                }

                if (isValidTrackField(performer) && isValidTrackField(title)) {
                    return ProgramAnnouncement(
                        rawText = text,
                        performer = performer,
                        trackTitle = title
                    )
                }
            }

            return ProgramAnnouncement(
                rawText = text,
                isStationBanner = true
            )
        }

        private fun isSignalingText(text: String): Boolean =
            text.lowercase(Locale.ROOT) in signalingTexts ||
                addressPattern.matches(text) ||
                controlTokenPattern.matches(text)

        private fun isValidTrackField(text: String): Boolean =
            text.lowercase(Locale.ROOT) !in signalingTexts &&
                !addressPattern.matches(text) &&
                text.any { it.isLetterOrDigit() }
    }
}

data class TrackDisplayLines(
    val headline: String = "",
    val detail: String = "",
    val isMuted: Boolean = false
)

/**
 * Builds station and now-playing metadata for phone and automotive hosts.
 *
 * Station and custom artwork URIs identify mutable provider routes, not image
 * revisions. Keep these addresses stable for existing callers. Consumers must
 * revalidate the provider before reusing pixels or persistent thumbnails:
 * replacements and artwork preferences can change the result at the same URI.
 * File validation and fallback selection remain the provider's responsibility.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class SessionMetadataComposer(
    private val context: Context,
    private val prefs: AppPreferences
) {
    fun stationArtworkUri(station: RadioStation): Uri {
        val key = PlaylistM3uCodec.stableKey(station.channelId)
        val extension = prefs.customArtworkPath(station.channelId)
            ?.substringAfterLast('/')
            ?.substringAfterLast('.', "jpg")
            ?.lowercase(Locale.ROOT)

        val address = when (extension) {
            "jpg", "jpeg", "png" -> ArtworkAccessPolicy.Address(
                kind = ArtworkAccessPolicy.RouteKind.CUSTOM,
                name = "$key.$extension"
            )

            else -> ArtworkAccessPolicy.Address(
                kind = ArtworkAccessPolicy.RouteKind.STATION,
                name = key
            )
        }

        return Uri.parse(
            ArtworkAccessPolicy.contentAddress(
                authority = ArtworkContentProvider.providerAuthority(context),
                address = address
            )
        )
    }

    fun composeStationItemMetadata(
        station: RadioStation,
        collectionName: String? = null,
        androidAuto: Boolean = false
    ): MediaMetadata {
        val category = normalizeText(station.category)
        val collection = normalizeText(collectionName)
        val album = if (BuildConfig.IS_AUTOMOTIVE) {
            collection.takeIf { it.isNotEmpty() }
        } else {
            normalizeText(station.title).ifBlank { collection }
        }
        val subtitle = when {
            BuildConfig.IS_AUTOMOTIVE -> category
            androidAuto -> category
            else -> station.title
        }
        val description = when {
            BuildConfig.IS_AUTOMOTIVE || androidAuto -> joinDescription(category, collection)
            else -> album.orEmpty()
        }

        return radioStationBuilder(
            artworkUri = stationArtworkUri(station),
            extras = stationExtras(station)
        )
            .setTitle(station.title)
            .setDisplayTitle(station.title)
            .setArtist(station.title)
            .setStation(station.title)
            .setSubtitle(subtitle)
            .setAlbumTitle(album)
            .setGenre(category)
            .setDescription(description)
            .setReleaseYear(null)
            .build()
    }

    fun composeNowPlayingMetadata(
        station: RadioStation,
        announcement: ProgramAnnouncement?,
        recordingMeta: TrackArtworkResolver.RecordingMeta?,
        audioSpecs: DecodedAudioSpecs?,
        trackArtworkUri: Uri?,
        collectionName: String?,
        diagnosticMode: Boolean,
        artworkLoading: Boolean = false,
        androidAuto: Boolean = false
    ): MediaMetadata {
        val musicAnnouncement = announcement?.takeIf { it.isMusicTrack }
        val eligibleMeta = recordingMeta.takeIf { musicAnnouncement != null }
        val showReleaseYear = prefs.showReleaseYear
        val trackLines = formatTrackLines(
            announcement = announcement,
            meta = eligibleMeta,
            showReleaseYear = showReleaseYear
        )

        val collection = normalizeText(collectionName)
        val compactQuality = normalizeText(audioSpecs?.summaryLine())
        val visibleQuality = if (prefs.showAudioQuality) compactQuality else ""
        val releaseTitle = normalizeText(eligibleMeta?.releaseTitle)
        val normalizedStation = normalizeText(station.title)
        val album = if (BuildConfig.IS_AUTOMOTIVE) {
            releaseTitle
                .ifBlank { collection }
                .ifBlank { station.title }
        } else {
            // Bluetooth AVRCP only carries title/artist/album (not station), so
            // put the station name first in album instead of the collection label.
            joinDescription(normalizedStation, releaseTitle)
                .ifBlank { collection }
        }
        val artist = if (musicAnnouncement != null) {
            selectedTrackPerformer(musicAnnouncement, eligibleMeta)
        } else {
            station.title
        }

        val effectivePlayMode = prefs.playMode.effective(prefs.mostListenedModeEnabled)
        val playModeLabel = if (
            (BuildConfig.IS_AUTOMOTIVE || androidAuto) &&
            effectivePlayMode != QueuePlayMode.SAVED_ORDER
        ) {
            effectivePlayMode.label
        } else {
            ""
        }

        val hostLines = AutomotiveText.playback(
            station = station.title,
            title = trackLines.headline,
            artist = trackLines.detail,
            album = album,
            quality = audioSpecs,
            collection = collection,
            artworkLoading = artworkLoading,
            playMode = playModeLabel,
            showAudioQuality = prefs.showAudioQuality,
            compactAutomotiveLayout = BuildConfig.IS_AUTOMOTIVE
        )

        val resolvedTitle = trackLines.headline.ifBlank { station.title }
        // On Phone without Android Auto, keep QueueItem description (title/subtitle/description)
        // aligned with MediaMetadata (title/artist/album) so AOSP Bluetooth AVRCP MediaPlayerWrapper
        // passes isMetadataSynced() and immediately dispatches track updates.
        // On projected Android Auto, Coolwalk only renders title + subtitle, so surface the
        // station name (and context when no music track is active) in subtitle.
        val subtitle = when {
            BuildConfig.IS_AUTOMOTIVE -> hostLines.subtitle
            androidAuto && musicAnnouncement != null ->
                joinDescription(trackLines.detail.ifBlank { artist }, normalizedStation)
            androidAuto -> {
                if (!resolvedTitle.equals(station.title, ignoreCase = true)) {
                    joinDescription(normalizedStation, visibleQuality)
                } else {
                    joinDescription(collection, visibleQuality, playModeLabel)
                        .ifBlank { normalizedStation }
                }
            }
            else -> artist
        }
        val description = when {
            BuildConfig.IS_AUTOMOTIVE -> hostLines.description
            androidAuto -> joinDescription(collection, visibleQuality, playModeLabel)
                .ifBlank { album }
            else -> album
        }

        val extras = stationExtras(station).apply {
            if (audioSpecs != null) {
                if (audioSpecs.bitrateKbps > 0) {
                    putInt(EXTRA_BITRATE_KBPS, audioSpecs.bitrateKbps)
                }
                if (audioSpecs.formatName.isNotBlank()) {
                    putString(EXTRA_CODEC, audioSpecs.formatName)
                }
                if (audioSpecs.sampleRateHz > 0) {
                    putInt(EXTRA_SAMPLE_RATE_HZ, audioSpecs.sampleRateHz)
                }
                if (audioSpecs.channels > 0) {
                    putInt(EXTRA_CHANNELS, audioSpecs.channels)
                }
            }
            if (compactQuality.isNotEmpty()) {
                putString(EXTRA_STREAM_QUALITY, compactQuality)
            }
        }

        return radioStationBuilder(
            artworkUri = trackArtworkUri ?: stationArtworkUri(station),
            extras = extras
        )
            .setTitle(trackLines.headline.ifBlank { station.title })
            .setDisplayTitle(hostLines.title)
            .setArtist(artist)
            .setStation(station.title)
            .setSubtitle(subtitle)
            .setAlbumTitle(album)
            .setGenre(normalizeText(station.category))
            .setDescription(description)
            .setReleaseYear(
                visibleReleaseYear(eligibleMeta?.releaseYear, showReleaseYear)
            )
            .build()
    }

    private fun stationExtras(station: RadioStation): Bundle =
        Bundle().apply {
            putString(EXTRA_STATION, station.title)
            putString(EXTRA_STATION_NAME, station.title)
        }

    private fun radioStationBuilder(
        artworkUri: Uri,
        extras: Bundle
    ): MediaMetadata.Builder =
        MediaMetadata.Builder()
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setArtworkUri(artworkUri)
            .setExtras(extras)

    companion object {
        const val EXTRA_STATION: String =
            "com.impostorlabs.streamingradio.STATION"
        const val EXTRA_STATION_NAME: String =
            "com.impostorlabs.streamingradio.STATION_NAME"
        const val EXTRA_BITRATE_KBPS: String =
            "com.impostorlabs.streamingradio.BITRATE_KBPS"
        const val EXTRA_CODEC: String =
            "com.impostorlabs.streamingradio.CODEC"
        const val EXTRA_SAMPLE_RATE_HZ: String =
            "com.impostorlabs.streamingradio.SAMPLE_RATE_HZ"
        const val EXTRA_CHANNELS: String =
            "com.impostorlabs.streamingradio.CHANNELS"
        const val EXTRA_STREAM_QUALITY: String =
            "com.impostorlabs.streamingradio.STREAM_QUALITY"

        fun formatTrackLines(
            announcement: ProgramAnnouncement?,
            meta: TrackArtworkResolver.RecordingMeta?,
            showReleaseYear: Boolean
        ): TrackDisplayLines {
            if (announcement == null || announcement.isSignalingToken) {
                return TrackDisplayLines(isMuted = true)
            }

            if (!announcement.isMusicTrack) {
                return TrackDisplayLines(
                    headline = normalizeText(announcement.rawText),
                    isMuted = true
                )
            }

            val title = selectedTrackTitle(announcement, meta)
            val performer = selectedTrackPerformer(announcement, meta)
            val year = visibleReleaseYear(meta?.releaseYear, showReleaseYear)
            val detail = listOfNotNull(
                performer.takeIf { it.isNotEmpty() },
                year?.toString()
            ).joinToString(COMPONENT_SEPARATOR)

            return TrackDisplayLines(
                headline = title,
                detail = detail,
                isMuted = false
            )
        }
    }
}
