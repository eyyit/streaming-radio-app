package com.impostorlabs.streamingradio.playback

import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.IOException

/** Keeps a broadcaster's image reference attached to its own announcement. */
internal class StreamArtworkState {
    private sealed interface ArtworkPresence {
        object NotProvided : ArtworkPresence
        object ExplicitlyCleared : ArtworkPresence
        data class ImageAddress(val url: String) : ArtworkPresence
    }

    private data class BroadcastArtwork(
        val title: String? = null,
        val reference: ArtworkPresence = ArtworkPresence.NotProvided
    )

    private var broadcastArtwork = BroadcastArtwork()

    fun update(update: IcyArtworkParser.Update): Boolean {
        val recorded = broadcastArtwork
        val hasTitle = update.hasTitle && update.title != null
        val incomingTitle = update.title?.trim()
        val startsAnnouncement =
            hasTitle && !titlesAgree(recorded.title, incomingTitle)
        val announcementArtwork = when {
            startsAnnouncement -> BroadcastArtwork(title = incomingTitle)
            else -> recorded
        }
        val suppliedReference = if (update.hasArtwork) {
            suppliedArtwork(update.artworkUrl)
        } else {
            null
        }

        val replacement = when {
            // Empty titles end the association, including any image in that event.
            hasTitle && incomingTitle.isNullOrEmpty() ->
                BroadcastArtwork(title = incomingTitle)
            suppliedReference != null ->
                announcementArtwork.copy(reference = suppliedReference)
            else -> announcementArtwork
        }

        if (replacement == recorded) return false
        broadcastArtwork = replacement
        return true
    }

    fun matches(raw: String?): Boolean {
        val announcementTitle = broadcastArtwork.title
        if (announcementTitle.isNullOrBlank()) return false
        return titlesAgree(announcementTitle, raw)
    }

    fun urlFor(raw: String?): String? {
        if (!matches(raw)) return null
        return when (val imageReference = broadcastArtwork.reference) {
            is ArtworkPresence.ImageAddress -> imageReference.url
            ArtworkPresence.NotProvided,
            ArtworkPresence.ExplicitlyCleared -> null
        }
    }

    fun isExplicitlyClearedFor(raw: String?): Boolean =
        matches(raw) && broadcastArtwork.reference == ArtworkPresence.ExplicitlyCleared

    fun clear() {
        broadcastArtwork = BroadcastArtwork()
    }

    /** Null or malformed input leaves existing artwork untouched. */
    private fun suppliedArtwork(address: String?): ArtworkPresence? {
        val value = address?.trim() ?: return null
        if (value.isEmpty()) return ArtworkPresence.ExplicitlyCleared

        val boundedAddress = IcyArtworkParser.validArtworkUrl(value) ?: return null
        return try {
            ArtworkPresence.ImageAddress(
                SafeHttp.checkedUrl(boundedAddress, allowHttp = false).toExternalForm()
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun titlesAgree(recordedTitle: String?, incomingTitle: String?): Boolean {
        if (recordedTitle == null) return false
        return recordedTitle.trim().equals(incomingTitle?.trim(), ignoreCase = true)
    }
}
