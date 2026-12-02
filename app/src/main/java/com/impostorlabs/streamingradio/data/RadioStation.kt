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

import java.lang.Character
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

enum class CatalogSourceKind {
    EMBEDDED,
    USER_LIST,
    DIRECTORY
}

data class AudioFeed(
    val endpointUrl: String,
    val bitrateKbps: Int = 0,
    val descriptor: String
) {
    internal val advertisedKilobitsPerSecond: Int
        get() = bitrateKbps
}

data class RadioStation(
    val channelId: String,
    val title: String,
    val streamUri: String,
    val category: String,
    val sourceKind: CatalogSourceKind = CatalogSourceKind.EMBEDDED,
    val alternateFeeds: List<AudioFeed> = emptyList(),
    val artworkLink: String? = null,
    val bundledIcon: String? = null
) {
    val sessionItemId: String
        get() = CHANNEL_PREFIX + channelId

    fun availableFeeds(): List<AudioFeed> =
        if (alternateFeeds.isNotEmpty()) {
            alternateFeeds
        } else {
            listOf(
                AudioFeed(
                    endpointUrl = streamUri,
                    bitrateKbps = 0,
                    descriptor = ""
                )
            )
        }

    companion object {
        const val CHANNEL_PREFIX: String = "ch:"
        const val SCOPE_QUERY_KEY: String = "ctx"
        const val ART_FRAGMENT_KEY: String = "art"

        fun parseChannelId(mediaId: String?): String? {
            if (mediaId == null || !mediaId.startsWith(CHANNEL_PREFIX)) {
                return null
            }

            val channelId = basePortion(mediaId).substring(CHANNEL_PREFIX.length)
            return channelId.takeUnless { it.isBlank() }
        }

        fun scopedMediaId(baseMediaId: String, scopeParent: String): String {
            val encodedParent = URLEncoder.encode(scopeParent, "UTF-8")
            return "${basePortion(baseMediaId)}?$SCOPE_QUERY_KEY=$encodedParent"
        }

        fun extractScopeParent(mediaId: String?): String? {
            if (mediaId == null) {
                return null
            }

            val withoutFragment = mediaId.substringBefore('#')
            val queryStart = withoutFragment.indexOf('?')
            if (queryStart < 0) {
                return null
            }

            val query = withoutFragment.substring(queryStart + 1)
            for (parameter in query.split('&')) {
                val separator = parameter.indexOf('=')
                val encodedKey = if (separator < 0) {
                    parameter
                } else {
                    parameter.substring(0, separator)
                }

                if (decodeQueryPart(encodedKey) != SCOPE_QUERY_KEY) {
                    continue
                }

                val encodedValue = if (separator < 0) {
                    ""
                } else {
                    parameter.substring(separator + 1)
                }

                return decodeQueryPart(encodedValue)?.takeUnless { it.isBlank() }
            }

            return null
        }

        fun artworkTaggedMediaId(baseMediaId: String, artDigest: String): String =
            "${baseMediaId.substringBefore('#')}#$ART_FRAGMENT_KEY=$artDigest"

        private fun basePortion(mediaId: String): String =
            mediaId.substringBefore('?').substringBefore('#')

        private fun decodeQueryPart(value: String): String? =
            try {
                URLDecoder.decode(value, "UTF-8")
            } catch (_: Exception) {
                null
            }
    }
}

fun httpUrlOrNull(raw: String?): String? {
    val value = raw?.trim() ?: return null
    if (value.isEmpty()) {
        return null
    }
    if (value.any { it.isWhitespace() || Character.isISOControl(it) }) {
        return null
    }

    return try {
        val uri = URI(value)
        val scheme = uri.scheme
        if (
            !scheme.equals("http", ignoreCase = true) &&
            !scheme.equals("https", ignoreCase = true)
        ) {
            return null
        }
        if (uri.host.isNullOrBlank()) {
            return null
        }

        uri.normalize().toASCIIString()
    } catch (_: Exception) {
        null
    }
}

object StationJson {
    fun encode(stations: List<RadioStation>): JSONArray {
        val result = JSONArray()
        for (station in stations) {
            result.put(encodeStation(station))
        }
        return result
    }

    fun decode(raw: String): List<RadioStation> =
        try {
            decode(JSONArray(raw))
        } catch (_: Exception) {
            emptyList()
        }

    fun decode(array: JSONArray): List<RadioStation> {
        val stations = mutableListOf<RadioStation>()
        for (index in 0 until array.length()) {
            val station = try {
                array.optJSONObject(index)?.let { decodeStation(it) }
            } catch (_: Exception) {
                null
            }

            if (station != null) {
                stations.add(station)
            }
        }
        return stations
    }

    private fun encodeStation(station: RadioStation): JSONObject {
        val feeds = JSONArray()
        for (feed in station.alternateFeeds) {
            feeds.put(encodeFeed(feed))
        }

        return JSONObject()
            .put("channelId", station.channelId)
            .put("title", station.title)
            .put("streamUri", station.streamUri)
            .put("category", station.category)
            .put("sourceKind", station.sourceKind.name)
            .put("alternateFeeds", feeds)
            .put("artworkLink", station.artworkLink ?: JSONObject.NULL)
            .put("bundledIcon", station.bundledIcon ?: JSONObject.NULL)
    }

    private fun encodeFeed(feed: AudioFeed): JSONObject =
        JSONObject()
            .put("endpointUrl", feed.endpointUrl)
            .put("bitrateKbps", feed.bitrateKbps)
            .put("descriptor", feed.descriptor)

    private fun decodeStation(record: JSONObject): RadioStation? {
        val channelId = record.decodedText("channelId")
            ?: record.decodedText("id")
            ?: return null
        val title = record.decodedText("title")
            ?: record.decodedText("name")
            ?: return null
        val streamUri = httpUrlOrNull(
            record.decodedText("streamUri") ?: record.decodedText("streamUrl")
        ) ?: return null

        return RadioStation(
            channelId = channelId,
            title = title,
            streamUri = streamUri,
            category = record.decodedText("category") ?: record.decodedText("genre") ?: "",
            sourceKind = decodeSourceKind(
                record.decodedText("sourceKind") ?: record.decodedText("source")
            ),
            alternateFeeds = decodeFeeds(
                record.optJSONArray("alternateFeeds") ?: record.optJSONArray("streams")
            ),
            artworkLink = httpUrlOrNull(
                record.decodedText("artworkLink") ?: record.decodedText("logoUrl")
            ),
            bundledIcon = record.decodedText("bundledIcon") ?: record.decodedText("logoDrawable")
        )
    }

    private fun decodeSourceKind(value: String?): CatalogSourceKind =
        when (value?.uppercase()) {
            "USER_M3U" -> CatalogSourceKind.USER_LIST
            "RADIO_BROWSER" -> CatalogSourceKind.DIRECTORY
            "BUNDLED" -> CatalogSourceKind.EMBEDDED
            else -> CatalogSourceKind.values().firstOrNull {
                it.name.equals(value, ignoreCase = true)
            } ?: CatalogSourceKind.EMBEDDED
        }

    private fun decodeFeeds(array: JSONArray?): List<AudioFeed> {
        if (array == null) {
            return emptyList()
        }

        val feeds = mutableListOf<AudioFeed>()
        for (index in 0 until array.length()) {
            val record = array.optJSONObject(index) ?: continue
            val feed = decodeFeed(record) ?: continue
            feeds.add(feed)
        }
        return feeds
    }

    private fun decodeFeed(record: JSONObject): AudioFeed? {
        val endpointUrl = httpUrlOrNull(
            record.decodedText("endpointUrl") ?: record.decodedText("url")
        ) ?: return null

        val bitrate = if (record.has("bitrateKbps")) {
            record.optInt("bitrateKbps", 0)
        } else {
            record.optInt("bitrate", 0)
        }
        return AudioFeed(
            endpointUrl = endpointUrl,
            bitrateKbps = bitrate.coerceAtLeast(0),
            descriptor = record.decodedText("descriptor") ?: record.decodedText("label") ?: ""
        )
    }

    private fun JSONObject.decodedText(key: String): String? {
        val value = opt(key) as? String ?: return null
        return value.trim().takeIf { it.isNotEmpty() }
    }
}
