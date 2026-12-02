package com.impostorlabs.streamingradio.data

import java.net.URI

/** Builds station text from descriptive fields and address components safe to display. */
object StationText {
    private val genericStreamStems = setOf("", "stream", "live", "listen", "radio", "audio")

    fun fallbackName(url: String): String {
        val streamAddress = runCatching { URI(url) }.getOrNull() ?: return "Internet station"
        val hostCaption = streamAddress.host?.removePrefix("www.") ?: return "Internet station"
        val finalPathSegment = streamAddress.path.orEmpty().trimEnd('/').substringAfterLast('/')
        val stationCaption = finalPathSegment.substringBeforeLast('.', finalPathSegment)

        return when (stationCaption.lowercase()) {
            in genericStreamStems -> hostCaption
            else -> "$hostCaption / $stationCaption"
        }
    }

    fun subtitle(station: RadioStation): String {
        val categoryCaption = station.category.takeUnless {
            it.isBlank() || it == "Playlist"
        }
        val hostCaption = runCatching {
            URI(station.streamUri).host?.removePrefix("www.")
        }.getOrNull()

        return listOfNotNull(categoryCaption, hostCaption).distinct().joinToString(" · ")
    }
}
