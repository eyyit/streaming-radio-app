/*
 * Copyright Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.data

import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object DirectoryLookupClient {
    private const val MAX_ENDPOINT_ATTEMPTS: Int = 3
    private const val MAX_RESPONSE_BYTES: Int = 1_048_576

    private val UNSUPPORTED_CODECS: Set<String> = setOf(
        "WMA", "ASF", "RA", "REALAUDIO", "MMS", "MMSH",
        "H.264", "H.265", "HEVC", "VP8", "VP9", "AV1", "MPEG-4"
    )

    private fun isUnsupportedCodec(codec: String): Boolean {
        if (codec.isEmpty()) return false
        return codec.split(',', ';', '/', ' ')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { it in UNSUPPORTED_CODECS }
    }

    enum class DirectoryFilter(
        val id: String,
        val label: String,
        val tag: String? = null,
        val countryCode: String? = null
    ) {
        POPULAR("popular", "Popular"),
        US("us", "US", countryCode = "US"),
        POP("pop", "Pop", tag = "pop"),
        ROCK("rock", "Rock", tag = "rock"),
        HIP_HOP("hiphop", "Hip-Hop", tag = "hiphop"),
        RAP("rap", "Rap", tag = "rap"),
        COUNTRY("country", "Country", tag = "country"),
        METAL("metal", "Metal", tag = "metal"),
        ELECTRONIC("electronic", "Electronic", tag = "electronic"),
        JAZZ("jazz", "Jazz", tag = "jazz"),
        RNB("rnb", "R&B", tag = "rnb"),
        SOUL("soul", "Soul", tag = "soul"),
        BLUES("blues", "Blues", tag = "blues"),
        INDIE("indie", "Indie", tag = "indie"),
        CLASSICAL("classical", "Classical", tag = "classical"),
        AMBIENT("ambient", "Ambient", tag = "ambient"),
        REGGAE("reggae", "Reggae", tag = "reggae"),
        OLDIES("oldies", "Oldies", tag = "oldies"),
        EIGHTIES("80s", "80s", tag = "80s"),
        NEWS("news", "News", tag = "news"),
        TALK("talk", "Talk", tag = "talk")
    }

    enum class CodecFilter(
        val id: String,
        val label: String,
        val serverCodec: String? = null
    ) {
        ANY("any", "Any"),
        MP3("mp3", "MP3", serverCodec = "MP3"),
        AAC("aac", "AAC"),
        FLAC("flac", "FLAC", serverCodec = "FLAC"),
        OGG("ogg", "OGG", serverCodec = "OGG");

        fun matches(stationCodec: String): Boolean {
            if (this == ANY) return true
            val normalized = stationCodec.trim().uppercase(Locale.US)
            return when (this) {
                ANY -> true
                MP3 -> normalized == "MP3"
                AAC -> normalized == "AAC" || normalized == "AAC+" || normalized.startsWith("AAC")
                FLAC -> normalized == "FLAC"
                OGG -> normalized == "OGG" || normalized == "OPUS" || normalized.startsWith("OGG")
            }
        }
    }

    enum class SortOrder(
        val id: String,
        val label: String,
        val apiOrder: String
    ) {
        POPULAR("popular", "Popular", "votes"),
        // Fetch top-voted real stations (limit=100) then rank client-side by perceptual qualityScore;
        // Radio Browser's raw order=bitrate returns stations with typo bitrates like 96000/64000 bps.
        BITRATE("bitrate", "Best quality", "votes")
    }

    data class DirectoryLogo(
        val url: String,
        val name: String,
        val stream: String,
        val votes: Int
    )

    data class DirectoryStation(
        val stationUuid: String,
        val name: String,
        val streamUrl: String,
        val country: String,
        val tags: String,
        val codec: String,
        val bitrateKbps: Int,
        val faviconUrl: String?,
        val votes: Int,
        val countryCode: String = "",
        val state: String = "",
        val language: String = "",
        val homepageUrl: String? = null
    ) {
        val primaryGenre: String
            get() = tags.split(',')
                .asSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                }
                .orEmpty()

        val genresLine: String
            get() {
                val seen = HashSet<String>()
                val countryLower = country.trim().lowercase(Locale.US)
                val codeLower = countryCode.trim().lowercase(Locale.US)
                fun titleCaseTag(raw: String): String = raw.split(' ')
                    .filter { it.isNotEmpty() }
                    .joinToString(" ") { word ->
                        word.replaceFirstChar { ch ->
                            if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
                        }
                    }

                val cleaned = tags.split(',')
                    .asSequence()
                    .map { it.trim() }
                    .filter { tag ->
                        tag.isNotEmpty() &&
                            tag.length <= 28 &&
                            !tag.startsWith("http", ignoreCase = true) &&
                            tag.lowercase(Locale.US) != countryLower &&
                            tag.lowercase(Locale.US) != codeLower &&
                            seen.add(tag.lowercase(Locale.US))
                    }
                    .take(3)
                    .map(::titleCaseTag)
                    .joinToString(" · ")
                if (cleaned.isNotEmpty()) return cleaned
                val fallback = tags.split(',')
                    .asSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("http", ignoreCase = true) }
                    ?.take(48)
                    .orEmpty()
                return if (fallback.isNotEmpty()) titleCaseTag(fallback) else ""
            }

        val countryPillLabel: String
            get() = countryCode.trim().uppercase(Locale.US).ifBlank {
                country.trim().take(12)
            }

        val locationAndGenre: String
            get() {
                val parts = ArrayList<String>(2)
                if (country.isNotBlank()) parts += country
                if (primaryGenre.isNotBlank()) parts += primaryGenre
                return parts.joinToString(" · ")
            }

        val qualityLabel: String
            get() {
                val cleanCodec = codec.trim().uppercase(Locale.US)
                return when {
                    cleanCodec.isNotEmpty() && bitrateKbps > 0 -> "$cleanCodec · ${bitrateKbps} kbps"
                    cleanCodec.isNotEmpty() -> cleanCodec
                    bitrateKbps > 0 -> "${bitrateKbps} kbps"
                    else -> ""
                }
            }

        val qualityScore: Int
            get() {
                val c = codec.trim().uppercase(Locale.US)
                val isLossless = c == "FLAC" || c == "ALAC" || c == "PCM" || c == "WAV"
                if (isLossless) {
                    return maxOf(bitrateKbps.coerceAtMost(1500), 600)
                }
                if (bitrateKbps <= 0) {
                    return when {
                        c.startsWith("OPUS") || c.startsWith("AAC") || c.startsWith("OGG") -> 2
                        c == "MP3" -> 1
                        else -> 0
                    }
                }
                val effectiveBitrate = bitrateKbps.coerceAtMost(384)
                val multiplier = when {
                    c == "OPUS" || c.contains("OPUS") -> 1.55
                    c == "AAC+" || c == "HE-AAC" || c == "AACP" ->
                        if (effectiveBitrate <= 128) 1.45 else 1.35
                    c == "AAC" || c.startsWith("AAC") || c == "M4A" -> 1.35
                    c == "OGG" || c.startsWith("OGG") || c == "VORBIS" -> 1.25
                    c == "MP3" -> 1.00
                    else -> 0.90
                }
                return (effectiveBitrate * multiplier + 0.5).toInt()
            }

        val subtitle: String
            get() {
                val parts = ArrayList<String>(3)
                if (country.isNotBlank()) parts += country
                if (primaryGenre.isNotBlank()) parts += primaryGenre
                val quality = buildString {
                    if (codec.isNotBlank()) append(codec.uppercase(Locale.US))
                    if (bitrateKbps > 0) {
                        if (isNotEmpty()) append(' ')
                        append("${bitrateKbps}k")
                    }
                }
                if (quality.isNotBlank()) parts += quality
                return parts.joinToString(" · ")
            }

        fun toRadioStation(): RadioStation =
            RadioStation(
                channelId = "stream_${PlaylistM3uCodec.stableKey(streamUrl)}",
                title = name,
                streamUri = streamUrl,
                category = primaryGenre,
                sourceKind = CatalogSourceKind.DIRECTORY,
                artworkLink = faviconUrl
            )
    }

    sealed class LogoSearchOutcome {
        data class Success(
            val logos: List<DirectoryLogo>
        ) : LogoSearchOutcome()

        object Failure : LogoSearchOutcome()
    }

    sealed class StationSearchOutcome {
        data class Success(
            val stations: List<DirectoryStation>
        ) : StationSearchOutcome()

        object Failure : StationSearchOutcome()
    }

    sealed class IcyProbeOutcome {
        data class Supported(
            val nowPlaying: String?,
            val icyName: String?
        ) : IcyProbeOutcome()

        object NotDetected : IcyProbeOutcome()
        object Unavailable : IcyProbeOutcome()
    }

    suspend fun probeIcyMetadata(
        streamUrl: String,
        timeoutMs: Int = 3_500
    ): IcyProbeOutcome = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val safeUrl = httpUrlOrNull(streamUrl) ?: return@withContext IcyProbeOutcome.Unavailable
        try {
            val sample = SafeHttp.probeIcyMetadata(
                url = safeUrl,
                userAgent = StationCatalog.HTTP_AGENT,
                timeoutMs = timeoutMs,
                allowHttp = true
            )
            if (sample.metaInt > 0) {
                IcyProbeOutcome.Supported(
                    nowPlaying = parseIcyStreamTitle(sample.rawMetadataBlock),
                    icyName = sample.icyName
                )
            } else {
                IcyProbeOutcome.NotDetected
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            IcyProbeOutcome.Unavailable
        }
    }

    internal fun parseIcyStreamTitle(rawBlock: String?): String? {
        if (rawBlock.isNullOrBlank()) return null
        val match = Regex("StreamTitle='([^']*)'", RegexOption.IGNORE_CASE).find(rawBlock)
            ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun searchStations(
        query: String = "",
        filter: DirectoryFilter = DirectoryFilter.POPULAR,
        codecFilter: CodecFilter = CodecFilter.ANY,
        minBitrateKbps: Int = 0,
        sortOrder: SortOrder = SortOrder.POPULAR,
        limit: Int = 40,
        timeoutMs: Int = 8_000
    ): StationSearchOutcome = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

        val trimmedQuery = query.trim().take(80)
        val clampedLimit = limit.coerceIn(1, 100)
        val fetchLimit = if (
            codecFilter != CodecFilter.ANY ||
            minBitrateKbps > 0 ||
            sortOrder == SortOrder.BITRATE
        ) {
            maxOf(clampedLimit, 100)
        } else {
            clampedLimit
        }
        val searchPath = buildStationSearchPath(
            query = trimmedQuery,
            filter = filter,
            limit = fetchLimit,
            codecFilter = codecFilter,
            sortOrder = sortOrder
        )
        val endpoints = endpointSnapshot()

        for (origin in endpoints) {
            currentCoroutineContext().ensureActive()

            val stations = try {
                val payload = SafeHttp.getText(
                    url = origin + searchPath,
                    maxBytes = MAX_RESPONSE_BYTES,
                    userAgent = StationCatalog.HTTP_AGENT,
                    timeoutMs = timeoutMs
                )
                parseStations(payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }

            currentCoroutineContext().ensureActive()

            if (stations != null) {
                val filteredPrimary = filterAndSortStations(
                    stations = stations,
                    codecFilter = codecFilter,
                    minBitrateKbps = minBitrateKbps,
                    sortOrder = sortOrder,
                    limit = clampedLimit
                )
                if (filteredPrimary.isEmpty() && trimmedQuery.isNotEmpty()) {
                    val fallbackPaths = buildList {
                        if (filter.tag == null) {
                            add(
                                buildTagFallbackSearchPath(
                                    query = trimmedQuery,
                                    filter = filter,
                                    limit = fetchLimit,
                                    codecFilter = codecFilter,
                                    sortOrder = sortOrder
                                )
                            )
                        }
                        if (filter.countryCode == null) {
                            add(
                                buildCountryFallbackSearchPath(
                                    query = trimmedQuery,
                                    filter = filter,
                                    limit = fetchLimit,
                                    codecFilter = codecFilter,
                                    sortOrder = sortOrder
                                )
                            )
                        }
                    }
                    for (fallbackPath in fallbackPaths) {
                        currentCoroutineContext().ensureActive()
                        val fallbackStations = try {
                            val fallbackPayload = SafeHttp.getText(
                                url = origin + fallbackPath,
                                maxBytes = MAX_RESPONSE_BYTES,
                                userAgent = StationCatalog.HTTP_AGENT,
                                timeoutMs = timeoutMs
                            )
                            parseStations(fallbackPayload)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        val filteredFallback = fallbackStations?.let {
                            filterAndSortStations(
                                stations = it,
                                codecFilter = codecFilter,
                                minBitrateKbps = minBitrateKbps,
                                sortOrder = sortOrder,
                                limit = clampedLimit
                            )
                        }
                        if (!filteredFallback.isNullOrEmpty()) {
                            return@withContext StationSearchOutcome.Success(filteredFallback)
                        }
                    }
                }
                return@withContext StationSearchOutcome.Success(filteredPrimary)
            }
        }

        StationSearchOutcome.Failure
    }

    internal fun filterAndSortStations(
        stations: List<DirectoryStation>,
        codecFilter: CodecFilter = CodecFilter.ANY,
        minBitrateKbps: Int = 0,
        sortOrder: SortOrder = SortOrder.POPULAR,
        limit: Int = 40
    ): List<DirectoryStation> {
        val filtered = stations.filter { station ->
            codecFilter.matches(station.codec) &&
                (minBitrateKbps <= 0 || station.bitrateKbps >= minBitrateKbps)
        }
        val ordered = when (sortOrder) {
            SortOrder.POPULAR -> filtered
            SortOrder.BITRATE -> filtered.sortedWith(
                compareByDescending<DirectoryStation> { it.qualityScore }
                    .thenByDescending { it.bitrateKbps }
                    .thenByDescending { it.votes }
            )
        }
        return ordered.take(limit.coerceAtLeast(1))
    }

    internal fun parseStations(payload: String): List<DirectoryStation> {
        val records = JSONArray(payload)
        val seenStreams = HashSet<String>()
        val stations = ArrayList<DirectoryStation>()

        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            val candidate = parseDirectoryStation(record) ?: continue
            if (!seenStreams.add(candidate.streamUrl)) {
                continue
            }
            stations.add(candidate)
        }

        return stations
    }

    internal fun buildStationSearchPath(
        query: String,
        filter: DirectoryFilter,
        limit: Int,
        codecFilter: CodecFilter = CodecFilter.ANY,
        sortOrder: SortOrder = SortOrder.POPULAR
    ): String {
        val parameters = ArrayList<Pair<String, String>>(8)
        if (query.isNotEmpty()) {
            parameters += "name" to query
        }
        filter.tag?.let { parameters += "tag" to it }
        filter.countryCode?.let { parameters += "countrycode" to it }
        codecFilter.serverCodec?.let { parameters += "codec" to it }
        parameters += "limit" to limit.toString()
        parameters += "hidebroken" to "true"
        parameters += "order" to sortOrder.apiOrder
        parameters += "reverse" to "true"

        return parameters.joinToString(
            separator = "&",
            prefix = "/json/stations/search?"
        ) { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }
    }

    internal fun buildTagFallbackSearchPath(
        query: String,
        filter: DirectoryFilter,
        limit: Int,
        codecFilter: CodecFilter = CodecFilter.ANY,
        sortOrder: SortOrder = SortOrder.POPULAR
    ): String {
        val parameters = ArrayList<Pair<String, String>>(7)
        parameters += "tag" to query.lowercase(Locale.US)
        filter.countryCode?.let { parameters += "countrycode" to it }
        codecFilter.serverCodec?.let { parameters += "codec" to it }
        parameters += "limit" to limit.toString()
        parameters += "hidebroken" to "true"
        parameters += "order" to sortOrder.apiOrder
        parameters += "reverse" to "true"
        return parameters.joinToString(
            separator = "&",
            prefix = "/json/stations/search?"
        ) { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }
    }

    internal fun buildCountryFallbackSearchPath(
        query: String,
        filter: DirectoryFilter,
        limit: Int,
        codecFilter: CodecFilter = CodecFilter.ANY,
        sortOrder: SortOrder = SortOrder.POPULAR
    ): String {
        val parameters = ArrayList<Pair<String, String>>(7)
        parameters += "country" to query
        filter.tag?.let { parameters += "tag" to it }
        codecFilter.serverCodec?.let { parameters += "codec" to it }
        parameters += "limit" to limit.toString()
        parameters += "hidebroken" to "true"
        parameters += "order" to sortOrder.apiOrder
        parameters += "reverse" to "true"
        return parameters.joinToString(
            separator = "&",
            prefix = "/json/stations/search?"
        ) { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }
    }

    private fun parseDirectoryStation(record: JSONObject): DirectoryStation? {
        val rawName = record.optString("name")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (rawName.isEmpty()) {
            return null
        }

        val resolvedStream = record.optString("url_resolved").trim()
        val rawStream = if (resolvedStream.isEmpty()) {
            record.optString("url").trim()
        } else {
            resolvedStream
        }
        val streamUrl = httpUrlOrNull(rawStream) ?: return null

        val codec = record.optString("codec").trim().uppercase(Locale.US)
        if (isUnsupportedCodec(codec)) {
            return null
        }

        val name = if (rawName.length > CatalogLimits.MAX_NAME) {
            rawName.substring(0, CatalogLimits.MAX_NAME).trim()
        } else {
            rawName
        }
        if (name.isEmpty()) {
            return null
        }

        val uuid = record.optString("stationuuid").trim()
            .ifEmpty { PlaylistM3uCodec.stableKey(streamUrl) }
        val country = record.optString("country").trim()
        val countryCode = record.optString("countrycode").trim().uppercase(Locale.US)
        val state = record.optString("state").trim()
        val language = record.optString("language").trim()
        val homepage = httpUrlOrNull(record.optString("homepage"))
        val tags = record.optString("tags").trim()
        val rawBitrate = record.optInt("bitrate", 0).coerceAtLeast(0)
        val bitrate = normalizeBitrateKbps(rawBitrate)
        val favicon = httpUrlOrNull(record.optString("favicon"))
        val votes = record.optInt("votes", 0).coerceAtLeast(0)

        return DirectoryStation(
            stationUuid = uuid,
            name = name,
            streamUrl = streamUrl,
            country = country,
            tags = tags,
            codec = codec,
            bitrateKbps = bitrate,
            faviconUrl = favicon,
            votes = votes,
            countryCode = countryCode,
            state = state,
            language = language,
            homepageUrl = homepage
        )
    }

    internal fun normalizeBitrateKbps(rawBitrate: Int): Int {
        if (rawBitrate <= 0) return 0
        // Some Radio Browser entries mistakenly record bps (e.g. 64000, 96000, 128000) instead of kbps.
        val normalized = if (rawBitrate >= 8_000) rawBitrate / 1_000 else rawBitrate
        return normalized.coerceIn(0, 3_000)
    }

    suspend fun searchArtwork(
        query: String,
        limit: Int = 80,
        timeoutMs: Int = 8_000
    ): LogoSearchOutcome = withContext(ArtworkWorkScheduler.dispatcher) {
        currentCoroutineContext().ensureActive()

        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return@withContext LogoSearchOutcome.Success(emptyList())
        }

        val searchPath = buildSearchPath(trimmedQuery, limit.coerceIn(1, 200))
        val endpoints = endpointSnapshot()

        for (origin in endpoints) {
            currentCoroutineContext().ensureActive()

            val logos = try {
                val payload = SafeHttp.getText(
                    url = origin + searchPath,
                    maxBytes = MAX_RESPONSE_BYTES,
                    userAgent = StationCatalog.HTTP_AGENT,
                    timeoutMs = timeoutMs
                )
                parseArtwork(payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }

            currentCoroutineContext().ensureActive()

            if (logos != null) {
                return@withContext LogoSearchOutcome.Success(logos)
            }
        }

        LogoSearchOutcome.Failure
    }

    internal fun parseArtwork(payload: String): List<DirectoryLogo> {
        val records = JSONArray(payload)
        val seenImages = HashSet<String>()
        val logos = ArrayList<DirectoryLogo>()

        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            val imageUrl = httpUrlOrNull(record.optString("favicon")) ?: continue

            // Reserve the image before validating the remaining station fields.
            if (!seenImages.add(imageUrl)) {
                continue
            }

            val candidate = parseStation(record, imageUrl) ?: continue
            logos.add(candidate)
        }

        return logos
    }

    internal fun endpointSnapshot(): List<String> =
        listOf(
            "https://all.api.radio-browser.info",
            "https://de1.api.radio-browser.info",
            "https://de2.api.radio-browser.info"
        ).distinct().take(MAX_ENDPOINT_ATTEMPTS)

    private fun buildSearchPath(query: String, limit: Int): String {
        val parameters = listOf(
            "name" to query,
            "limit" to limit.toString(),
            "hidebroken" to "true",
            "order" to "votes",
            "reverse" to "true"
        )
        return parameters.joinToString(
            separator = "&",
            prefix = "/json/stations/search?"
        ) { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }
    }

    private fun parseStation(record: JSONObject, imageUrl: String): DirectoryLogo? {
        val name = record.optString("name").trim()
        if (name.isEmpty()) {
            return null
        }

        val resolvedStream = record.optString("url_resolved").trim()
        val stream = if (resolvedStream.isEmpty()) {
            record.optString("url").trim()
        } else {
            resolvedStream
        }

        if (httpUrlOrNull(stream) == null) {
            return null
        }

        return DirectoryLogo(
            url = imageUrl,
            name = name,
            stream = stream,
            votes = record.optInt("votes", 0).coerceAtLeast(0)
        )
    }
}
