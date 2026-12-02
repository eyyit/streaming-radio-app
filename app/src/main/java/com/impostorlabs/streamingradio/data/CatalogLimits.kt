package com.impostorlabs.streamingradio.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Rejects oversized input before it can replace a previously accepted playlist. */
object CatalogLimits {
    // Payload and source admission ceilings.
    const val MAX_BYTES = 1_048_576
    const val MAX_SOURCES = 16
    const val MAX_STATIONS_PER_SOURCE = 500

    // Every source row consumes capacity, even when streams appear in multiple lists.
    const val MAX_CATALOG_STATIONS = 2_000

    // Additional detached identities. Favorites, active playback, explicit
    // exclusions and bounded history are protected independently of this allowance.
    const val MAX_RETAINED_IDENTITIES = 2_000

    // Text-field and parser-line admission ceilings.
    const val MAX_URL = 4_096
    const val MAX_NAME = 512
    const val MAX_GROUP = 256
    const val MAX_ID = 512
    const val MAX_LINE = 16_384

    private const val READ_CHUNK_BYTES = 8_192

    fun field(value: String?, maximum: Int, label: String) {
        require(value == null || value.length <= maximum) {
            "$label exceeds $maximum characters; keeping saved playlist"
        }
    }

    fun body(body: String) {
        require(body.length <= MAX_BYTES && body.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) {
            "Playlist exceeds $MAX_BYTES bytes; keeping saved playlist"
        }
    }

    fun sources(sources: List<PlaylistSource>) {
        require(sources.size <= MAX_SOURCES) {
            "At most $MAX_SOURCES playlists are supported"
        }
        for (playlistSource in sources) {
            field(playlistSource.id, MAX_ID, "Playlist ID")
            field(playlistSource.url, MAX_URL, "Playlist URL")
            field(playlistSource.name, MAX_NAME, "Playlist name")

            val sourceScheme = runCatching {
                java.net.URI(playlistSource.url).scheme?.lowercase()
            }.getOrNull()
            require(sourceScheme !in setOf("local", "file", "content") || playlistSource.isLocal) {
                "Unsupported local playlist source"
            }
        }
    }

    fun catalog(stations: Collection<List<RadioStation>>) {
        val admittedRowCount = stations.sumOf { sourceStations -> sourceStations.size.toLong() }
        require(admittedRowCount <= MAX_CATALOG_STATIONS) {
            "Combined playlists exceed $MAX_CATALOG_STATIONS station entries; keeping saved playlists"
        }
    }

    /** Builds and checks a candidate without modifying the current catalog. */
    fun replacement(
        current: Map<String, List<RadioStation>>,
        url: String,
        stations: List<RadioStation>
    ): Map<String, List<RadioStation>> {
        val candidateCatalog = current + (url to stations)
        catalog(candidateCatalog.values)
        return candidateCatalog
    }

    fun commitReplacement(
        current: Map<String, List<RadioStation>>,
        url: String,
        stations: List<RadioStation>,
        persist: () -> Unit
    ): Map<String, List<RadioStation>> {
        val admittedCatalog = replacement(current, url, stations)
        persist()
        return admittedCatalog
    }

    /** Applies the byte ceiling and rejects malformed UTF-8 without replacing bytes. */
    fun readBody(input: InputStream): String {
        val acceptedBytes = ByteArrayOutputStream()
        val readChunk = ByteArray(READ_CHUNK_BYTES)
        while (true) {
            val bytesRead = input.read(readChunk)
            if (bytesRead < 0) break

            if (bytesRead == 0) {
                val next = input.read()
                if (next < 0) break
                require(acceptedBytes.size() < MAX_BYTES) {
                    "Saved playlist exceeds $MAX_BYTES bytes"
                }
                acceptedBytes.write(next)
                continue
            }

            val candidateByteCount = acceptedBytes.size().toLong() + bytesRead
            require(candidateByteCount <= MAX_BYTES) {
                "Saved playlist exceeds $MAX_BYTES bytes"
            }
            acceptedBytes.write(readChunk, 0, bytesRead)
        }

        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(acceptedBytes.toByteArray()))
            .toString()
    }
}
