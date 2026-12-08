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
                "countrycode": "us",
                "tags": "jazz, smooth jazz, united states, lounge",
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
              },
              {
                "stationuuid": "u6",
                "name": "Video TV Stream",
                "url_resolved": "https://stream.example/tv.m3u8",
                "codec": "AAC,H.264",
                "bitrate": 6324
              }
            ]
        """.trimIndent()

        val parsed = DirectoryLookupClient.parseStations(payload)
        assertEquals(2, parsed.size)

        val first = parsed[0]
        assertEquals("Harbor Jazz 91.5", first.name)
        assertEquals("https://stream.example/jazz", first.streamUrl)
        assertEquals("Jazz", first.primaryGenre)
        assertEquals("Jazz · Smooth Jazz · Lounge", first.genresLine)
        assertEquals("US", first.countryPillLabel)
        assertEquals("United States · Jazz", first.locationAndGenre)
        assertEquals("AAC · 128 kbps", first.qualityLabel)
        assertEquals("United States · Jazz · AAC 128k", first.subtitle)
        assertEquals("https://img.example/hj.png", first.faviconUrl)

        val second = parsed[1]
        assertEquals("Fallback URL Station", second.name)
        assertEquals("https://stream.example/indie", second.streamUrl)
        assertEquals("United Kingdom · Indie", second.locationAndGenre)
        assertEquals("MP3 · 192 kbps", second.qualityLabel)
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

    @Test fun filterAndSortByCodecBitrateAndOrder() {
        val stations = listOf(
            DirectoryLookupClient.DirectoryStation("1", "Low MP3", "https://s/1", "US", "classical", "MP3", 64, null, 500),
            DirectoryLookupClient.DirectoryStation("2", "High AAC+", "https://s/2", "US", "classical", "AAC+", 256, null, 100),
            DirectoryLookupClient.DirectoryStation("3", "Mid AAC", "https://s/3", "UK", "classical", "AAC", 192, null, 300),
            DirectoryLookupClient.DirectoryStation("4", "FLAC Stream", "https://s/4", "FR", "classical", "FLAC", 850, null, 50)
        )

        val aac192 = DirectoryLookupClient.filterAndSortStations(
            stations = stations,
            codecFilter = DirectoryLookupClient.CodecFilter.AAC,
            minBitrateKbps = 192,
            sortOrder = DirectoryLookupClient.SortOrder.BITRATE
        )
        assertEquals(listOf("High AAC+", "Mid AAC"), aac192.map { it.name })

        val bitratePath = DirectoryLookupClient.buildStationSearchPath(
            query = "classical",
            filter = DirectoryLookupClient.DirectoryFilter.CLASSICAL,
            limit = 100,
            codecFilter = DirectoryLookupClient.CodecFilter.FLAC,
            sortOrder = DirectoryLookupClient.SortOrder.BITRATE
        )
        assertTrue(bitratePath.contains("codec=FLAC"))
        assertTrue(bitratePath.contains("order=votes"))
        assertEquals(96, DirectoryLookupClient.normalizeBitrateKbps(96000))
        assertEquals(128, DirectoryLookupClient.normalizeBitrateKbps(128000))
        assertEquals(320, DirectoryLookupClient.normalizeBitrateKbps(320))
    }

    @Test fun customPlaylistsFromDirectoryAreIndependent() {
        val repo = fresh()
        val classical1 = DirectoryLookupClient.DirectoryStation(
            "c1", "WQXR", "https://stream.example/wqxr", "US", "classical", "MP3", 128, null, 200
        )
        val classical2 = DirectoryLookupClient.DirectoryStation(
            "c2", "Classic FM", "https://stream.example/cfm", "UK", "classical", "AAC", 192, null, 180
        )
        val jazz1 = DirectoryLookupClient.DirectoryStation(
            "j1", "Jazz FM", "https://stream.example/jfm", "UK", "jazz", "MP3", 192, null, 150
        )

        val classicalSource = repo.addDirectoryStationToPlaylist(classical1, newPlaylistName = "Classical")
        assertEquals("Classical", classicalSource.name)
        assertTrue(classicalSource.isLocal)
        assertFalse(classicalSource.isDirectory)

        val updatedClassical = repo.addDirectoryStationToPlaylist(classical2, targetSourceId = classicalSource.id)
        assertEquals(classicalSource.id, updatedClassical.id)
        assertEquals(2, repo.sourceStations(classicalSource.id).size)

        val dirSource = repo.addDirectoryStation(jazz1)
        assertEquals(PlaylistLibrary.DIRECTORY_COLLECTION_ID, dirSource.id)
        assertEquals(2, repo.playlists().size)
        assertTrue(repo.hasStreamInSource(classicalSource.id, classical1.streamUrl))
        assertFalse(repo.hasStreamInSource(dirSource.id, classical1.streamUrl))

        assertTrue(repo.removeDirectoryStationFromPlaylist(classical1.streamUrl, classicalSource.id))
        assertEquals(1, repo.sourceStations(classicalSource.id).size)
        assertTrue(repo.removeDirectoryStationFromPlaylist(classical2.streamUrl, classicalSource.id))
        assertEquals(1, repo.playlists().size)
    }

    @Test fun parseIcyStreamTitleExtractsLiveTrackMetadata() {
        assertEquals(
            "Radiohead - Reckoner",
            DirectoryLookupClient.parseIcyStreamTitle("StreamTitle='Radiohead - Reckoner';StreamUrl='';")
        )
        assertEquals(null, DirectoryLookupClient.parseIcyStreamTitle("StreamTitle='';"))
        assertEquals(null, DirectoryLookupClient.parseIcyStreamTitle(null))
    }

    @Test fun qualitySortRanksCodecEfficiencyAboveRawBitrate() {
        val mp3160 = DirectoryLookupClient.DirectoryStation("1", "MP3 160", "https://s/1", "US", "rock", "MP3", 160, null, 500)
        val aac160 = DirectoryLookupClient.DirectoryStation("2", "AAC 160", "https://s/2", "US", "rock", "AAC", 160, null, 100)
        val mp3192 = DirectoryLookupClient.DirectoryStation("3", "MP3 192", "https://s/3", "US", "rock", "MP3", 192, null, 300)
        val flac = DirectoryLookupClient.DirectoryStation("4", "FLAC", "https://s/4", "FR", "rock", "FLAC", 850, null, 50)
        val aac320 = DirectoryLookupClient.DirectoryStation("5", "AAC 320", "https://s/5", "US", "rock", "AAC", 320, null, 200)
        val mp3320 = DirectoryLookupClient.DirectoryStation("6", "MP3 320", "https://s/6", "US", "rock", "MP3", 320, null, 400)

        assertTrue(aac160.qualityScore > mp3160.qualityScore)
        assertTrue(aac160.qualityScore > mp3192.qualityScore)
        assertTrue(aac320.qualityScore > mp3320.qualityScore)
        assertTrue(flac.qualityScore > aac320.qualityScore)

        val sorted = DirectoryLookupClient.filterAndSortStations(
            stations = listOf(mp3160, aac160, mp3192, flac, aac320, mp3320),
            sortOrder = DirectoryLookupClient.SortOrder.BITRATE
        )
        assertEquals(
            listOf("FLAC", "AAC 320", "MP3 320", "AAC 160", "MP3 192", "MP3 160"),
            sorted.map { it.name }
        )
    }

    @Test fun reorderLocalPlaylistPersistsAcrossReload() {
        val repo = fresh()
        val s1 = DirectoryLookupClient.DirectoryStation("1", "WQXR", "https://s/1", "US", "classical", "AAC", 128, null, 100)
        val s2 = DirectoryLookupClient.DirectoryStation("2", "Classic FM", "https://s/2", "GB", "classical", "MP3", 192, null, 90)
        val s3 = DirectoryLookupClient.DirectoryStation("3", "BR-Klassik", "https://s/3", "DE", "classical", "MP3", 128, null, 80)

        val src = repo.addDirectoryStationToPlaylist(s1, newPlaylistName = "Classical")
        repo.addDirectoryStationToPlaylist(s2, targetSourceId = src.id)
        repo.addDirectoryStationToPlaylist(s3, targetSourceId = src.id)

        assertEquals(listOf("WQXR", "Classic FM", "BR-Klassik"), repo.sourceStations(src.id).map { it.title })
        assertTrue(repo.reorderLocalPlaylist(src.id, listOf(s3.streamUrl, s1.streamUrl, s2.streamUrl)))
        assertEquals(listOf("BR-Klassik", "WQXR", "Classic FM"), repo.sourceStations(src.id).map { it.title })

        val reloaded = fresh()
        assertEquals(listOf("BR-Klassik", "WQXR", "Classic FM"), reloaded.sourceStations(src.id).map { it.title })

        // Move a station from Classical to a brand-new Jazz playlist
        val movedStation = reloaded.sourceStations(src.id).first()
        val jazzSrc = reloaded.moveStationToLocalPlaylist(
            station = movedStation,
            fromSourceId = src.id,
            newPlaylistName = "Jazz",
            copyOnly = false
        )
        assertEquals("Jazz", jazzSrc.name)
        assertEquals(listOf("BR-Klassik"), reloaded.sourceStations(jazzSrc.id).map { it.title })
        assertEquals(listOf("WQXR", "Classic FM"), reloaded.sourceStations(src.id).map { it.title })

        // Copy a station from Classical to Jazz (keeps it in Classical too)
        val copiedStation = reloaded.sourceStations(src.id).first()
        reloaded.moveStationToLocalPlaylist(
            station = copiedStation,
            fromSourceId = src.id,
            targetSourceId = jazzSrc.id,
            copyOnly = true
        )
        assertEquals(listOf("BR-Klassik", "WQXR"), reloaded.sourceStations(jazzSrc.id).map { it.title })
        assertEquals(listOf("WQXR", "Classic FM"), reloaded.sourceStations(src.id).map { it.title })
    }
}
