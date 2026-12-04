package com.impostorlabs.streamingradio.playback

/** Compact metadata lines shared with native playback and media-session consumers. */
object AutomotiveText {
    data class Lines(val title: String, val subtitle: String, val description: String)

    fun playback(
        station: String,
        title: String?,
        artist: String?,
        album: String?,
        quality: DecodedAudioSpecs?,
        collection: String = "",
        artworkLoading: Boolean = false,
        playMode: String = ""
    ): Lines {
        val trackTitle = title?.trim().orEmpty()
        val artistName = artist?.trim().orEmpty()

        val subtitle = PlaybackLineComposer(omitDuplicates = true)
            .include(artistName)
            .include(trackTitle)
            .build()

        val description = if (artworkLoading) {
            "Loading artwork…"
        } else {
            // Quality, collection, and play mode are independent fields, even if their text matches.
            // The station already has its own metadata field.
            PlaybackLineComposer(omitDuplicates = false)
                .include(quality?.summaryLine())
                .include(collection)
                .include(playMode)
                .build()
        }

        return Lines(
            title = trackTitle.ifBlank { station },
            subtitle = subtitle,
            description = description
        )
    }

    private class PlaybackLineComposer(private val omitDuplicates: Boolean) {
        private val included = HashSet<String>()
        private val line = StringBuilder()

        fun include(component: String?): PlaybackLineComposer {
            val text = component?.trim().orEmpty()
            if (text.isEmpty()) return this
            if (omitDuplicates && !included.add(text)) return this

            if (line.isNotEmpty()) line.append(" · ")
            line.append(text)
            return this
        }

        fun build(): String = line.toString()
    }
}
