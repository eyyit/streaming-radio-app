package com.impostorlabs.streamingradio.data

import java.security.MessageDigest
import java.util.Locale

/** Interprets playlist syntax before assembling admitted station records. */
object PlaylistM3uCodec {
    fun stableKey(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { octet ->
                (octet.toInt() and 0xff).toString(16).padStart(2, '0')
            }

    fun parse(body: String, sourceTag: String): List<RadioStation> {
        CatalogLimits.body(body)
        CatalogLimits.field(sourceTag, CatalogLimits.MAX_URL, "Playlist source")

        val assembler = StationAssembler(sourceTag)
        for (rawLine in body.removePrefix("\uFEFF").lineSequence()) {
            assembler.accept(LineSyntax.classify(rawLine))
        }
        return assembler.stations()
    }

    fun format(stations: List<RadioStation>): String {
        val output = StringBuilder("#EXTM3U\n")
        for (station in stations) {
            val safeTitle = sanitizeHeaderValue(station.title, CatalogLimits.MAX_NAME)
                .ifEmpty { "Station" }
            val safeGroup = sanitizeAttributeValue(station.category, CatalogLimits.MAX_GROUP)
            val safeLogo = station.artworkLink?.let { httpUrlOrNull(it) }.orEmpty()
            output.append("#EXTINF:-1")
            if (safeLogo.isNotEmpty()) {
                output.append(" tvg-logo=\"").append(escapeAttribute(safeLogo)).append('"')
            }
            if (safeGroup.isNotEmpty()) {
                output.append(" group-title=\"").append(escapeAttribute(safeGroup)).append('"')
            }
            output.append(',').append(safeTitle).append('\n')
            output.append(station.streamUri.trim()).append('\n')
        }
        return output.toString()
    }

    private fun sanitizeHeaderValue(raw: String, maxLen: Int): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .take(maxLen)

    private fun sanitizeAttributeValue(raw: String, maxLen: Int): String =
        sanitizeHeaderValue(raw, maxLen).replace('"', '\'')

    private fun escapeAttribute(raw: String): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace('"', '\'')
            .trim()

    private sealed class PlaylistLine {
        object Ignored : PlaylistLine()
        data class Section(val text: String) : PlaylistLine()
        data class Description(val text: String) : PlaylistLine()
        data class Address(val text: String) : PlaylistLine()
    }

    private object LineSyntax {
        private val sectionPattern =
            Regex("""^#\s*SECTION\s*:\s*(.*)$""", RegexOption.IGNORE_CASE)

        fun classify(rawLine: String): PlaylistLine {
            CatalogLimits.field(rawLine, CatalogLimits.MAX_LINE, "Playlist line")
            val text = rawLine.trim()
            if (text.isEmpty()) return PlaylistLine.Ignored

            require(!text.startsWith("#EXT-X-", ignoreCase = true)) {
                "HLS media playlists cannot be imported as station playlists"
            }

            sectionPattern.matchEntire(text)?.let { match ->
                return PlaylistLine.Section(match.groupValues[1])
            }
            return when {
                text.startsWith("#EXTINF:", ignoreCase = true) ->
                    PlaylistLine.Description(text.substringAfter(':'))
                text.startsWith('#') -> PlaylistLine.Ignored
                else -> PlaylistLine.Address(text)
            }
        }
    }

    private data class StationHints(
        val caption: String = "",
        val suggestedTitle: String = "",
        val groupLabel: String = "",
        val externalKey: String = "",
        val imageAddress: String = ""
    )

    private object MetadataReader {
        private val fieldPattern =
            Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+))""")

        fun section(text: String): String {
            CatalogLimits.field(text, CatalogLimits.MAX_GROUP, "Station group")
            return text.trim()
        }

        fun description(text: String): StationHints {
            val boundary = captionBoundary(text)
            val fieldsText = if (boundary == null) text else text.substring(0, boundary)
            val caption = if (boundary == null) "" else text.substring(boundary + 1)
            CatalogLimits.field(caption, CatalogLimits.MAX_NAME, "RadioStation name")

            val fields = mutableMapOf<String, String>()
            for (match in fieldPattern.findAll(fieldsText)) {
                val field = match.groupValues[1].lowercase(Locale.ROOT)
                val value = match.groups[2]?.value
                    ?: match.groups[3]?.value
                    ?: match.groupValues[4]
                validateField(field, value)
                fields[field] = value.trim()
            }

            return StationHints(
                caption = caption.trim(),
                suggestedTitle = fields["tvg-name"].orEmpty(),
                groupLabel = fields["group-title"].orEmpty(),
                externalKey = fields["tvg-id"].orEmpty(),
                imageAddress = fields["tvg-logo"].orEmpty()
            )
        }

        private fun captionBoundary(text: String): Int? {
            var closingQuote: Char? = null
            for ((position, character) in text.withIndex()) {
                if (closingQuote != null) {
                    if (character == closingQuote) closingQuote = null
                    continue
                }
                when (character) {
                    '\'', '"' -> closingQuote = character
                    ',' -> return position
                }
            }
            return null
        }

        private fun validateField(field: String, value: String) {
            when (field) {
                "tvg-name" ->
                    CatalogLimits.field(value, CatalogLimits.MAX_NAME, "RadioStation name")
                "group-title" ->
                    CatalogLimits.field(value, CatalogLimits.MAX_GROUP, "RadioStation group")
                "tvg-id" ->
                    CatalogLimits.field(value, CatalogLimits.MAX_ID, "RadioStation ID")
                "tvg-logo" ->
                    CatalogLimits.field(value, CatalogLimits.MAX_URL, "Artwork URL")
            }
        }
    }

    private class StationAssembler(private val source: String) {
        private val assembled = mutableListOf<RadioStation>()
        private val acceptedAddresses = HashSet<String>()
        private var nextDescription: StationHints? = null
        private var sectionLabel = ""
        private var playableRows = 0

        fun accept(line: PlaylistLine) {
            when (line) {
                PlaylistLine.Ignored -> Unit
                is PlaylistLine.Section ->
                    sectionLabel = MetadataReader.section(line.text)
                is PlaylistLine.Description ->
                    nextDescription = MetadataReader.description(line.text)
                is PlaylistLine.Address -> {
                    val hints = nextDescription ?: StationHints()
                    nextDescription = null
                    append(line.text, hints)
                }
            }
        }

        fun stations(): List<RadioStation> = assembled.toList()

        private fun append(address: String, hints: StationHints) {
            if (!address.startsWith("http://", ignoreCase = true) &&
                !address.startsWith("https://", ignoreCase = true)
            ) {
                return
            }

            CatalogLimits.field(address, CatalogLimits.MAX_URL, "Stream URL")
            val stream = httpUrlOrNull(address) ?: return

            // Duplicate rows still consume admission capacity and undergo field checks.
            playableRows += 1
            require(playableRows <= CatalogLimits.MAX_STATIONS_PER_SOURCE) {
                "Playlist exceeds ${CatalogLimits.MAX_STATIONS_PER_SOURCE} station entries"
            }

            val title = hints.caption.ifBlank {
                hints.suggestedTitle.ifBlank { StationText.fallbackName(stream) }
            }
            val category = hints.groupLabel.ifBlank { sectionLabel }
            CatalogLimits.field(title, CatalogLimits.MAX_NAME, "Station name")
            CatalogLimits.field(category, CatalogLimits.MAX_GROUP, "Station group")
            if (!acceptedAddresses.add(stream)) return

            val identity = hints.externalKey.ifBlank { stream }
            val framedIdentity = "${source.length}:$source:${identity.length}:$identity"
            assembled += RadioStation(
                channelId = "m3u_${stableKey(framedIdentity)}",
                title = title,
                streamUri = stream,
                category = category,
                sourceKind = CatalogSourceKind.USER_LIST,
                artworkLink = httpUrlOrNull(hints.imageAddress)
            )
        }
    }
}
