package com.impostorlabs.streamingradio.playback

import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.id3.TextInformationFrame

/** Reads title and artwork fields belonging to one timed metadata event. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object HlsStreamsMetadataParser {
    private const val EVENT_BYTE_LIMIT = 4080
    private const val IMAGE_REFERENCE_BYTE_LIMIT = 2048
    private const val ARTIST_TITLE_SEPARATOR = " - "

    fun parse(metadata: Metadata): IcyArtworkParser.Update? {
        val collected = EventAccumulator()
        repeat(metadata.length()) { index ->
            val frame = metadata[index]
            if (frame is TextInformationFrame && !collected.include(frame)) return null
        }
        return collected.toUpdate()
    }

    private enum class ImageState {
        ABSENT,
        PRESENT,
        AMBIGUOUS
    }

    private class EventAccumulator {
        private var titleValue: String? = null
        private var artistValue: String? = null
        private var artworkValue: String? = null
        private var artworkState = ImageState.ABSENT
        private var artworkBytes = 0
        private var eventBytes = 0

        fun include(frame: TextInformationFrame): Boolean {
            when {
                frame.id == "TIT2" -> {
                    if (titleValue != null || frame.values.size != 1) return false
                    val title = frame.values[0]
                    if (!includeBytes(title)) return false
                    titleValue = title
                }
                frame.id == "TPE1" -> {
                    if (artistValue != null || frame.values.size != 1) return false
                    val artist = frame.values[0]
                    if (!includeBytes(artist)) return false
                    artistValue = artist
                }
                frame.id == "TXXX" &&
                    frame.description?.equals("StreamArtwork", ignoreCase = true) == true -> {
                    if (!includeImage(frame)) return false
                }
            }
            return eventBytes <= EVENT_BYTE_LIMIT
        }

        private fun includeBytes(value: String): Boolean {
            eventBytes += boundedUtf8Size(value)
            return eventBytes <= EVENT_BYTE_LIMIT
        }

        private fun includeImage(frame: TextInformationFrame): Boolean {
            // Count ambiguous values too; duplicates cannot bypass the event cap.
            for (value in frame.values) {
                if (!includeBytes(value)) return false
            }

            if (artworkState != ImageState.ABSENT || frame.values.size != 1) {
                artworkState = ImageState.AMBIGUOUS
                artworkValue = null
                return true
            }

            val reference = frame.values[0]
            artworkState = ImageState.PRESENT
            artworkValue = reference
            artworkBytes = boundedUtf8Size(reference)
            return true
        }

        fun toUpdate(): IcyArtworkParser.Update? {
            val hasSong = titleValue != null
            val hasImage = artworkState != ImageState.ABSENT
            if ((!hasSong && !hasImage) || eventBytes > EVENT_BYTE_LIMIT) return null

            val title = titleValue
            val artist = artistValue?.trim()?.takeIf { it.isNotEmpty() }
            val pairedTitle = if (!title.isNullOrBlank() && artist != null) {
                if (eventBytes > EVENT_BYTE_LIMIT - ARTIST_TITLE_SEPARATOR.length) {
                    return null
                }
                artist + ARTIST_TITLE_SEPARATOR + title.trim()
            } else {
                // An empty TIT2 remains an explicit clear even with TPE1 present.
                // Artist-only events never manufacture a title.
                title
            }

            return IcyArtworkParser.Update(
                title = pairedTitle,
                artworkUrl = boundedImageReference(),
                hasTitle = hasSong,
                hasArtwork = hasImage,
            )
        }

        private fun boundedImageReference(): String? {
            if (artworkState != ImageState.PRESENT) return null
            if (artworkBytes > IMAGE_REFERENCE_BYTE_LIMIT) return null

            val reference = artworkValue ?: return null
            return if (reference.isEmpty()) "" else IcyArtworkParser.validArtworkUrl(reference)
        }

        /** Oversized fields need only a sentinel count, avoiding a large encoding allocation. */
        private fun boundedUtf8Size(value: String): Int {
            if (value.length > EVENT_BYTE_LIMIT) return EVENT_BYTE_LIMIT + 1
            return value.toByteArray(Charsets.UTF_8).size.coerceAtMost(EVENT_BYTE_LIMIT + 1)
        }
    }
}
