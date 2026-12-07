package com.impostorlabs.streamingradio.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DirectoryBrowseTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun fresh() = StationCatalog(context) {
        error("Unexpected remote playlist fetch: $it")
    }

    @Test fun parseStationsDeduplicatesFiltersUnsupportedAndFormatsSubtitle() {
        val payload = """
            [
              {
                "stationuuid": "u1",
                "name": "  Harbor   Jazz 91.5 ",
                "url_resolved": "https://stream.example/jazz",
                "country": "United States",
                "tags": "jazz, smooth jazz",
                "codec": "aac",
                "bitrate": 128,
                "favicon": "https://img.example/hj.png",
                "votes": 42
              },
              {
                "stationuuid": "u2",
                "name": "Duplicate Stream",
                "url_resolved": "https://stream.example/jazz",
                "country": "United States",
                "tags": "jazz",
                "codec": "mp3",
                "bitrate": 192
              },
              {
                "stationuuid": "u3",
                "name": "Legacy WMA",
                "url": "https://stream.example/old",
                "codec": "WMA",
                "bitrate": 64
              },
              {
                "stationuuid": "u4",
                "name": "Fallback URL Station",
                "url_resolved": "",
                "url": "https://stream.example/indie",
                "country": "United Kingdom",
                "tags": "indie",
                "codec": "MP3",
                "bitrate": 192,
                "favicon": ""
              },
              {
                "stationuuid": "u5",
                "name": "Bad Scheme",
                "url": "rtmp://stream.example/live",
                "codec": "AAC",
                "bitrate": 128
              }
            ]
        """.trimIndent()

        val parsed = DirectoryLookupClient.parseStations(payload)
        assertEquals(2, parsed.size)

        val first = parsed[0]
        assertEquals("Harbor Jazz 91.5", first.name)
        assertEquals("https://stream.example/jazz", first.streamUrl)
        assertEquals("Jazz", first.primaryGenre)
        assertEquals("United States · Jazz · AAC 128k", first.subtitle)
        assertEquals("https://img.example/hj.png", first.faviconUrl)

        val second = parsed[1]
        assertEquals("Fallback URL Station", second.name)
        assertEquals("https://stream.example/indie", second.streamUrl)
        assertEquals("United Kingdom · Indie · MP3 192k", second.subtitle)
        assertEquals(null, second.faviconUrl)
    }

    @Test fun buildStationSearchPathIncludesFilterAndQuery() {
        val popular = DirectoryLookupClient.buildStationSearchPath(
            query = "",
            filter = DirectoryLookupClient.DirectoryFilter.POPULAR,
            limit = 40
        )
        assertTrue(popular.startsWith("/json/stations/search?"))
        assertTrue(popular.contains("hidebroken=true"))
        assertTrue(popular.contains("order=votes"))
        assertTrue(popular.contains("reverse=true"))
        assertFalse(popular.contains("name="))
        assertFalse(popular.contains("tag="))

        val jazzQuery = DirectoryLookupClient.buildStationSearchPath(
            query = "harbor jazz",
            filter = DirectoryLookupClient.DirectoryFilter.JAZZ,
            limit = 25
        )
        assertTrue(jazzQuery.contains("name=harbor+jazz"))
        assertTrue(jazzQuery.contains("tag=jazz"))
        assertTrue(jazzQuery.contains("limit=25"))

        val us = DirectoryLookupClient.buildStationSearchPath(
            query = "",
            filter = DirectoryLookupClient.DirectoryFilter.US,
            limit = 30
        )
        assertTrue(us.contains("countrycode=US"))

        val hostile = DirectoryLookupClient.buildStationSearchPath(
            query = "rock & roll / ? # =",
            filter = DirectoryLookupClient.DirectoryFilter.POPULAR,
            limit = 20
        )
        assertTrue(hostile.contains("name=rock+%26+roll+%2F+%3F+%23+%3D"))

        val tagFallback = DirectoryLookupClient.buildTagFallbackSearchPath(
            query = "Afrobeat",
            filter = DirectoryLookupClient.DirectoryFilter.US,
            limit = 40
        )
        assertTrue(tagFallback.contains("tag=afrobeat"))
        assertTrue(tagFallback.contains("countrycode=US"))

        val countryFallback = DirectoryLookupClient.buildCountryFallbackSearchPath(
            query = "France",
            filter = DirectoryLookupClient.DirectoryFilter.JAZZ,
            limit = 40
        )
        assertTrue(countryFallback.contains("country=France"))
        assertTrue(countryFallback.contains("tag=jazz"))
    }

    @Test fun m3uFormatRoundTripsWithParse() {
        val input = listOf(
            RadioStation(
                channelId = "s1",
                title = "Harbor, Jazz \"Live\"",
                streamUri = "https://stream.example/harbor",
                category = "Jazz",
                sourceKind = CatalogSourceKind.DIRECTORY,
                artworkLink = "https://img.example/harbor.png"
            ),
            RadioStation(
                channelId = "s2",
                title = "Metro News",
                streamUri = "https://stream.example/news",
                category = "",
                sourceKind = CatalogSourceKind.DIRECTORY,
                artworkLink = null
            )
        )

        val body = PlaylistM3uCodec.format(input)
        val parsed = PlaylistM3uCodec.parse(body, PlaylistLibrary.DIRECTORY_COLLECTION_URL)

        assertEquals(2, parsed.size)
        assertEquals("Harbor, Jazz \"Live\"", parsed[0].title)
        assertEquals("https://stream.example/harbor", parsed[0].streamUri)
        assertEquals("Jazz", parsed[0].category)
        assertEquals("https://img.example/harbor.png", parsed[0].artworkLink)
        assertEquals("Metro News", parsed[1].title)
        assertEquals("https://stream.example/news", parsed[1].streamUri)
        assertEquals(null, parsed[1].artworkLink)
    }

    @Test fun addAndRemoveDirectoryStationsPersistAcrossReload() {
        val repo = fresh()
        val jazz = DirectoryLookupClient.DirectoryStation(
            stationUuid = "u1",
            name = "Harbor Jazz 91.5",
            streamUrl = "https://stream.example/jazz",
            country = "United States",
            tags = "jazz",
            codec = "AAC",
            bitrateKbps = 128,
            faviconUrl = "https://img.example/hj.png",
            votes = 100
        )
        val indie = DirectoryLookupClient.DirectoryStation(
            stationUuid = "u2",
            name = "Sunset Indie Radio",
            streamUrl = "https://stream.example/indie",
            country = "United Kingdom",
            tags = "indie",
            codec = "MP3",
            bitrateKbps = 192,
            faviconUrl = null,
            votes = 80
        )

        assertFalse(repo.hasStream(jazz.streamUrl))
        val source1 = repo.addDirectoryStation(jazz)
        assertTrue(source1.isLocal)
        assertTrue(source1.isDirectory)
        assertEquals(PlaylistLibrary.DIRECTORY_COLLECTION_NAME, source1.name)
        assertEquals(1, repo.sourceStations(source1.id).size)
        assertTrue(repo.hasStream(jazz.streamUrl))

        // Adding the same station twice is idempotent.
        repo.addDirectoryStation(jazz)
        assertEquals(1, repo.sourceStations(source1.id).size)

        // Adding a second station appends to the same Directory collection.
        val source2 = repo.addDirectoryStation(indie)
        assertEquals(source1.id, source2.id)
        assertEquals(2, repo.sourceStations(source2.id).size)
        assertTrue(repo.hasStream(indie.streamUrl))

        // Survives catalog reload.
        val reloaded = fresh()
        assertEquals(1, reloaded.playlists().size)
        assertTrue(reloaded.playlists().first().isDirectory)
        assertEquals(2, reloaded.all().size)
        assertTrue(reloaded.hasStream(jazz.streamUrl))
        assertTrue(reloaded.hasStream(indie.streamUrl))

        // Removing both stations cleanly removes the empty Directory playlist.
        assertTrue(reloaded.removeDirectoryStation(jazz.streamUrl))
        assertEquals(1, reloaded.all().size)
        assertFalse(reloaded.hasStream(jazz.streamUrl))
        assertTrue(reloaded.removeDirectoryStation(indie.streamUrl))
        assertTrue(reloaded.all().isEmpty())
        assertTrue(reloaded.playlists().isEmpty())
    }
}
