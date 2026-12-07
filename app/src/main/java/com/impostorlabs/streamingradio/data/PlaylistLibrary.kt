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

import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class PlaylistSource(
    val id: String,
    val url: String,
    val name: String,
    val stationCount: Int = 0
) {
    val isLocal: Boolean
        get() = PlaylistLibrary.isLocalSnapshot(url)

    val isDirectory: Boolean
        get() = PlaylistLibrary.isDirectoryCollection(url)
}

data class PlaylistStation(
    val station: RadioStation,
    val memberships: List<String>,
    val detached: Boolean = false
)

data class StationExclusion(
    val station: RadioStation,
    val removed: Boolean
)

object StationVisibility {
    fun encode(rules: List<StationExclusion>): String {
        val entries = JSONArray()
        for (rule in rules) {
            entries.put(
                JSONObject()
                    .put("stationKey", rule.station.channelId)
                    .put("label", rule.station.title)
                    .put("section", rule.station.category)
                    .put("endpoint", rule.station.streamUri)
                    .put("picture", rule.station.artworkLink ?: "")
                    .put("excludeEverywhere", rule.removed)
            )
        }
        return JSONObject()
            .put("revision", 1)
            .put("entries", entries)
            .toString()
    }

    fun decode(raw: String): List<StationExclusion> {
        return try {
            val legacy = raw.trimStart().startsWith("[")
            val entries = if (legacy) {
                JSONArray(raw)
            } else {
                val document = JSONObject(raw)
                require(document.getInt("revision") == 1) {
                    "Unsupported visibility record revision"
                }
                document.getJSONArray("entries")
            }
            List(entries.length()) { index ->
                decodeEntry(entries.getJSONObject(index), legacy)
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun decodeEntry(
        entry: JSONObject,
        legacy: Boolean
    ): StationExclusion {
        val station = RadioStation(
            channelId = entry.getString(if (legacy) "id" else "stationKey"),
            title = entry.getString(if (legacy) "name" else "label"),
            streamUri = entry.getString(if (legacy) "stream" else "endpoint"),
            category = entry.optString(if (legacy) "genre" else "section", ""),
            sourceKind = CatalogSourceKind.USER_LIST,
            artworkLink = entry.optString(
                if (legacy) "logoUrl" else "picture",
                ""
            ).takeUnless { it.isBlank() }
        )
        return StationExclusion(
            station = station,
            removed = entry.getBoolean(
                if (legacy) "removed" else "excludeEverywhere"
            )
        )
    }

    fun exclude(
        rules: List<StationExclusion>,
        station: RadioStation,
        removed: Boolean
    ): List<StationExclusion> {
        return rules.filterNot { it.station.streamUri == station.streamUri } +
            StationExclusion(station, removed)
    }

    fun restore(
        rules: List<StationExclusion>,
        stream: String,
        sourceStreams: Set<String>
    ): List<StationExclusion> {
        if (stream !in sourceStreams) {
            return rules
        }
        return rules.filterNot { it.station.streamUri == stream }
    }

    fun visible(
        stations: List<RadioStation>,
        rules: List<StationExclusion>,
        all: Boolean
    ): List<RadioStation> {
        val blockedStreams = mutableSetOf<String>()
        val blockedIds = mutableSetOf<String>()
        for (rule in rules) {
            if (all || rule.removed) {
                blockedStreams.add(rule.station.streamUri)
                blockedIds.add(rule.station.channelId)
            }
        }
        return stations.filter { station ->
            station.streamUri !in blockedStreams &&
                station.channelId !in blockedIds
        }
    }

    fun favoriteIds(
        ids: Set<String>,
        rules: List<StationExclusion>
    ): Set<String> {
        val removedIds = rules.asSequence()
            .filter { it.removed }
            .map { it.station.channelId }
            .toSet()
        return ids.filterTo(linkedSetOf()) { it !in removedIds }
    }
}

object PlaylistLibrary {
    const val LOCAL_SNAPSHOT_URL: String = "local:saved-stations"
    const val DIRECTORY_COLLECTION_URL: String = "local:directory"
    const val DIRECTORY_COLLECTION_ID: String = "pl_directory"
    const val DIRECTORY_COLLECTION_NAME: String = "Directory"

    fun isDirectoryCollection(url: String): Boolean =
        url == DIRECTORY_COLLECTION_URL

    fun isLocalSnapshot(url: String): Boolean {
        return url == LOCAL_SNAPSHOT_URL ||
            url == DIRECTORY_COLLECTION_URL ||
            Regex(
                "local:imported:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-" +
                    "[0-9a-f]{4}-[0-9a-f]{12}"
            ).matches(url)
    }

    fun remoteSources(
        sources: List<PlaylistSource>
    ): List<PlaylistSource> {
        return sources.filterNot { it.isLocal }
    }

    fun reconcileRemoteUrls(
        current: List<PlaylistSource>,
        input: List<String>
    ): List<PlaylistSource> {
        val addresses = input.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .distinct()
            .toList()

        for (address in addresses) {
            CatalogLimits.field(address, CatalogLimits.MAX_URL, "Playlist URL")
            requireRemoteUrl(address)
        }

        val localCount = current.count { it.isLocal }
        require(
            addresses.size.toLong() + localCount.toLong() <=
                CatalogLimits.MAX_SOURCES.toLong()
        ) {
            "At most 16 playlists are supported"
        }

        val existingByUrl = remoteSources(current).associateBy { it.url }
        val replacement = addresses.mapIndexed { index, address ->
            existingByUrl[address] ?: PlaylistSource(
                id = "pl_${UUID.randomUUID()}",
                url = address,
                name = PlaylistNames.fromUrl(address, "Playlist ${index + 1}")
            )
        }.toMutableList()

        current.forEachIndexed { index, source ->
            if (source.isLocal) {
                replacement.add(index.coerceAtMost(replacement.size), source)
            }
        }

        CatalogLimits.sources(replacement)
        return replacement
    }

    fun parseCachedPlaylist(
        body: String,
        source: String
    ): List<RadioStation> {
        CatalogLimits.sources(
            listOf(
                PlaylistSource(
                    id = "cached",
                    url = source,
                    name = "Cached"
                )
            )
        )
        val stations = PlaylistM3uCodec.parse(body, source)
        require(stations.isNotEmpty()) {
            "No playable station entries"
        }
        return stations
    }

    fun requireRemoteUrl(url: String): Unit {
        val diagnostic = "Enter a valid HTTPS playlist URL, then try again."
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            throw IllegalArgumentException(diagnostic)
        }
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        ) {
            diagnostic
        }
    }

    fun stationId(
        stream: String,
        preferred: String,
        known: Map<String, String>,
        usedIds: Set<String> = known.values.toSet()
    ): String {
        val existing = known[stream]
        if (existing != null) {
            return existing
        }
        if (preferred.isNotBlank() && preferred !in usedIds) {
            return preferred
        }
        return "stream_${PlaylistM3uCodec.stableKey(stream)}"
    }

    fun favorites(
        active: List<RadioStation>,
        saved: List<RadioStation>,
        ids: Set<String>
    ): List<RadioStation> {
        val seen = mutableSetOf<String>()
        return buildList {
            for (stations in listOf(active, saved)) {
                for (station in stations) {
                    if (station.channelId in ids && seen.add(station.channelId)) {
                        add(station)
                    }
                }
            }
        }
    }

    fun aggregate(
        sources: List<Pair<PlaylistSource, List<RadioStation>>>
    ): List<PlaylistStation> {
        val grouped =
            linkedMapOf<String, Pair<RadioStation, MutableSet<String>>>()

        for ((source, stations) in sources) {
            for (station in stations) {
                val group = grouped.getOrPut(station.streamUri) {
                    station to linkedSetOf<String>()
                }
                group.second.add(source.id)
            }
        }

        return grouped.values.map { (station, memberships) ->
            PlaylistStation(
                station = station,
                memberships = memberships.toList(),
                detached = false
            )
        }
    }

    fun reconcileOrder(
        saved: List<String>,
        current: List<String>,
        discovered: List<String>
    ): List<String> {
        val available = current.toSet()
        return (saved.asSequence() + discovered.asSequence())
            .filter { it in available }
            .distinct()
            .toList()
    }

    fun move(
        order: List<String>,
        id: String,
        delta: Int
    ): List<String> {
        require(delta == -1 || delta == 1) {
            "delta must be -1 or 1"
        }

        val index = order.indexOf(id)
        if (index == -1) {
            return order
        }

        val destination = index + delta
        if (destination !in order.indices) {
            return order
        }

        return order.toMutableList().apply {
            this[index] = order[destination]
            this[destination] = order[index]
        }
    }

    fun sortByListeningTime(
        stations: List<RadioStation>,
        listeningTimeMs: (String) -> Long
    ): List<RadioStation> {
        return stations.sortedByDescending { station ->
            listeningTimeMs(station.channelId).coerceAtLeast(0L)
        }
    }
}
