package com.impostorlabs.streamingradio.playback

/** Compact metadata lines shared with native playback and media-session consumers. */
object AutomotiveText {
    private const val SEPARATOR = " · "
    private const val SUBTITLE_BUDGET = 36
    private const val DESCRIPTION_BUDGET = 38
    private const val MIN_STATION_SUBTITLE_BUDGET = 14
    private const val MIN_COMPONENT_BUDGET = 6

    data class Lines(val title: String, val subtitle: String, val description: String)

    fun playback(
        station: String,
        title: String?,
        artist: String?,
        album: String?,
        quality: DecodedAudioSpecs?,
        collection: String = "",
        artworkLoading: Boolean = false,
        playMode: String = "",
        showAudioQuality: Boolean = false,
        compactAutomotiveLayout: Boolean = true
    ): Lines {
        val stationName = station.trim()
        val trackTitle = title?.trim().orEmpty()
        val artistName = artist?.trim().orEmpty()
        val collectionName = collection.trim()
        val playModeLabel = playMode.trim()

        if (!compactAutomotiveLayout) {
            val subtitle = PlaybackLineComposer(omitDuplicates = true)
                .include(artistName)
                .include(trackTitle)
                .build()

            val description = if (artworkLoading) {
                "Loading artwork…"
            } else {
                PlaybackLineComposer(omitDuplicates = false)
                    .include(quality?.summaryLine())
                    .include(collectionName)
                    .include(playModeLabel)
                    .build()
            }

            return Lines(
                title = trackTitle.ifBlank { stationName },
                subtitle = subtitle,
                description = description
            )
        }

        val visibleStation = stationName.takeIf { it.isNotEmpty() && trackTitle.isNotEmpty() }.orEmpty()

        val subtitle = if (showAudioQuality) {
            composeBalancedPair(
                first = artistName,
                second = visibleStation,
                budget = SUBTITLE_BUDGET,
                minSecondBudget = MIN_STATION_SUBTITLE_BUDGET
            )
        } else {
            // Dedicated line for Artist when codec/bitrate is hidden: no clipping needed.
            artistName
        }

        val description = if (artworkLoading) {
            "Loading artwork…"
        } else if (showAudioQuality) {
            composeQualityDescription(
                quality = quality?.compactSlashLine().orEmpty(),
                collection = collectionName,
                playMode = playModeLabel
            )
        } else {
            composeStationDescription(
                station = visibleStation,
                collection = collectionName,
                playMode = playModeLabel
            )
        }

        return Lines(
            title = trackTitle.ifBlank { stationName },
            subtitle = subtitle,
            description = description
        )
    }

    private fun composeStationDescription(
        station: String,
        collection: String,
        playMode: String
    ): String {
        val reservedTail = if (playMode.isEmpty()) 0 else playMode.length + SEPARATOR.length
        val hasStation = station.isNotEmpty()
        val hasCollection = collection.isNotEmpty()

        val prefix = when {
            !hasStation && !hasCollection -> ""
            hasStation && !hasCollection -> {
                if (playMode.isEmpty()) station
                else ellipsizeWord(station, (DESCRIPTION_BUDGET - reservedTail).coerceAtLeast(MIN_COMPONENT_BUDGET))
            }
            !hasStation && hasCollection -> {
                if (playMode.isEmpty()) collection
                else ellipsizeWord(collection, (DESCRIPTION_BUDGET - reservedTail).coerceAtLeast(MIN_COMPONENT_BUDGET))
            }
            else -> {
                val pairBudget = (DESCRIPTION_BUDGET - reservedTail).coerceAtLeast(MIN_COMPONENT_BUDGET * 2 + SEPARATOR.length)
                composeBalancedPair(
                    first = station,
                    second = collection,
                    budget = pairBudget,
                    minSecondBudget = (pairBudget - SEPARATOR.length) / 2
                )
            }
        }

        return PlaybackLineComposer(omitDuplicates = false)
            .include(prefix)
            .include(playMode)
            .build()
    }

    private fun composeQualityDescription(
        quality: String,
        collection: String,
        playMode: String
    ): String {
        val fixedLength = quality.length +
            (if (quality.isNotEmpty() && playMode.isNotEmpty()) SEPARATOR.length else 0) +
            playMode.length

        val fittedCollection = if (collection.isEmpty()) {
            ""
        } else {
            val extraSep = if (quality.isNotEmpty() || playMode.isNotEmpty()) SEPARATOR.length else 0
            val available = DESCRIPTION_BUDGET - fixedLength - extraSep
            if (available >= collection.length) {
                collection
            } else {
                ellipsizeWord(collection, available.coerceAtLeast(MIN_COMPONENT_BUDGET))
            }
        }

        return PlaybackLineComposer(omitDuplicates = false)
            .include(quality)
            .include(fittedCollection)
            .include(playMode)
            .build()
    }

    private fun composeBalancedPair(
        first: String,
        second: String,
        budget: Int,
        minSecondBudget: Int
    ): String {
        if (first.isEmpty()) return second
        if (second.isEmpty()) return first

        val total = first.length + SEPARATOR.length + second.length
        if (total <= budget) return "$first$SEPARATOR$second"

        val contentBudget = (budget - SEPARATOR.length).coerceAtLeast(MIN_COMPONENT_BUDGET * 2)
        val half = contentBudget / 2
        val desiredSecondFloor = minSecondBudget.coerceIn(MIN_COMPONENT_BUDGET, contentBudget - MIN_COMPONENT_BUDGET)

        val secondAlloc: Int
        val firstAlloc: Int
        if (second.length <= desiredSecondFloor) {
            secondAlloc = second.length
            firstAlloc = (contentBudget - secondAlloc).coerceAtLeast(MIN_COMPONENT_BUDGET)
        } else if (first.length <= half) {
            firstAlloc = first.length
            secondAlloc = (contentBudget - firstAlloc).coerceAtLeast(MIN_COMPONENT_BUDGET)
        } else {
            secondAlloc = desiredSecondFloor.coerceAtMost(second.length)
            firstAlloc = (contentBudget - secondAlloc).coerceAtLeast(MIN_COMPONENT_BUDGET)
        }

        return "${ellipsizeWord(first, firstAlloc)}$SEPARATOR${ellipsizeWord(second, secondAlloc)}"
    }

    private fun ellipsizeWord(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return "…"
        val sliceLimit = maxChars - 1
        val raw = text.substring(0, sliceLimit)
        val lastSpace = raw.lastIndexOf(' ')
        val trimmed = if (lastSpace >= (sliceLimit / 2).coerceAtLeast(3)) {
            raw.substring(0, lastSpace)
        } else {
            raw
        }.trimEnd(' ', '·', '-', '–', '—', ',', '.', ':', ';', '(', '[', '/')
        val body = trimmed.ifEmpty { raw.trimEnd() }.ifEmpty { text.substring(0, sliceLimit) }
        return "$body…"
    }

    private class PlaybackLineComposer(private val omitDuplicates: Boolean) {
        private val included = HashSet<String>()
        private val line = StringBuilder()

        fun include(component: String?): PlaybackLineComposer {
            val text = component?.trim().orEmpty()
            if (text.isEmpty()) return this
            if (omitDuplicates && !included.add(text)) return this

            if (line.isNotEmpty()) line.append(SEPARATOR)
            line.append(text)
            return this
        }

        fun build(): String = line.toString()
    }
}
