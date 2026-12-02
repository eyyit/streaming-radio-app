package com.impostorlabs.streamingradio.data

import org.junit.Assert.*
import org.junit.Test

class PlaylistM3uCodecTest {
    @Test fun readsTvgNameAndUsefulUrlFallbackWithoutQuerySecrets() {
        val parsed = PlaylistM3uCodec.parse("#EXTINF:-1 tvg-name=\"My Station\",\nhttps://example.org/live?token=hidden\nhttps://other.example.org/mystation.aac?token=hidden", "test")
        assertEquals("My Station", parsed[0].title)
        assertEquals("other.example.org / mystation", parsed[1].title)
        assertFalse(parsed.any { "hidden" in it.title })
    }

    @Test fun identitySurvivesReorderAndExplicitIdSurvivesUrlChange() {
        val a = "#EXTINF:-1,A\nhttps://example.org/a"
        val b = "#EXTINF:-1 tvg-id=\"b\",B\nhttps://example.org/b"
        val first = PlaylistM3uCodec.parse("$a\n$b", "https://example.org/list")
        val reordered = PlaylistM3uCodec.parse("$b\n$a", "https://example.org/list")
        assertEquals(first.map { it.channelId }.toSet(), reordered.map { it.channelId }.toSet())
        val changed = PlaylistM3uCodec.parse(b.replace("org/b", "org/new"), "https://example.org/list")
        assertEquals(first[1].channelId, changed.single().channelId)
        assertNotEquals(first[0].channelId, PlaylistM3uCodec.parse(a, "other-source").single().channelId)
    }

    @Test fun parsesBomCrLfQuotedCommasAndFullQuery() {
        val result = PlaylistM3uCodec.parse("\uFEFF#EXTM3U\r\n#EXTINF:-1 group-title=\"Soul, Jazz\" tvg-logo=\"https://example.org/a.png\",Name, with comma\r\nhttps://example.org/radio?a=1&b=2", "test").single()
        assertEquals(CatalogSourceKind.USER_LIST, result.sourceKind)
        assertEquals("https://example.org/a.png", result.artworkLink)
        assertEquals("Soul, Jazz", result.category)
        assertEquals("Name, with comma", result.title)
        assertEquals("https://example.org/radio?a=1&b=2", result.streamUri)
    }

    @Test fun rejectsInvalidSchemesAndDeduplicatesStations() {
        val result = PlaylistM3uCodec.parse("<html>oops</html>\nfile:///etc/passwd\njavascript:bad\nhttps://example.org/a\nhttps://example.org/a", "test")
        assertEquals(1, result.size)
    }

    @Test fun sectionCommentsPersistAndExplicitGroupOverridesOneStation() {
        val body = """
            #EXTM3U
            # SECTION: Jazz
            #EXTINF:-1,First
            https://example.org/1
            #EXTINF:-1 group-title="Soul",Second
            https://example.org/2
            # ordinary comment
            #EXTINF:-1,Third
            https://example.org/3
            # SECTION: World
            #EXTINF:-1,Fourth
            https://example.org/4
        """.trimIndent()
        assertEquals(
            listOf("Jazz", "Soul", "Jazz", "World"),
            PlaylistM3uCodec.parse(body, "test").map { it.category }
        )
    }

    @Test fun scopedMediaIdsRoundTripUnicodeSectionsWithoutChangingChannelIdentity() {
        val parent = "browse/category/Jazz & 世界"
        val id = RadioStation.scopedMediaId("ch:u_123", parent)
        assertEquals("u_123", RadioStation.parseChannelId(id))
        assertEquals(parent, RadioStation.extractScopeParent(id))
        assertNull(RadioStation.extractScopeParent("ch:u_123"))
    }

    @Test fun commentsAndSectionsRetainMetadataButUnplayableAddressesConsumeIt() {
        val body = """
            #EXTINF:-1 tvg-name="Retained",
            # ordinary comment

            # SECTION: Dial
            https://example.org/one
            #EXTINF:-1,Discarded
            not-an-address
            https://example.org/two
        """.trimIndent()

        val stations = PlaylistM3uCodec.parse(body, "test")
        assertEquals("Retained", stations[0].title)
        assertEquals(StationText.fallbackName("https://example.org/two"), stations[1].title)
        assertEquals(listOf("Dial", "Dial"), stations.map { it.category })
    }

    @Test fun singleQuotesAndDuplicateCaseInsensitiveFieldsKeepTheirGrammar() {
        val body = """
            #EXTINF:-1 TVG-NAME='Earlier' tvg-name=Later GROUP-TITLE='Jazz, Soul' tvg-logo='https://images.example/logo.png',
            https://example.org/live
        """.trimIndent()

        val station = PlaylistM3uCodec.parse(body, "test").single()
        assertEquals("Later", station.title)
        assertEquals("Jazz, Soul", station.category)
        assertEquals("https://images.example/logo.png", station.artworkLink)
    }

    @Test fun normalizedDuplicateStreamsKeepTheFirstStationDescription() {
        val body = """
            #EXTINF:-1 tvg-id="first",First
            https://example.org/folder/../live
            #EXTINF:-1 tvg-id="second",Second
            https://example.org/live
        """.trimIndent()

        val station = PlaylistM3uCodec.parse(body, "test").single()
        assertEquals("First", station.title)
        assertEquals("https://example.org/live", station.streamUri)
    }

    @Test fun metadataLimitsApplyEvenWhenThereIsNoFollowingStream() {
        val oversized = "n".repeat(CatalogLimits.MAX_NAME + 1)
        assertThrows(IllegalArgumentException::class.java) {
            PlaylistM3uCodec.parse(
                "#EXTINF:-1 tvg-name=\"$oversized\" tvg-name=\"Short\",",
                "test"
            )
        }
    }

    @Test fun digestAndLengthFramedIdentitiesMatchEstablishedValues() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PlaylistM3uCodec.stableKey("abc")
        )
        assertEquals(
            "m3u_f78c2a234ff2c7f7b80275193cec5d069d2de05de57d10c53bde4a80f1019e23",
            PlaylistM3uCodec.parse(
                "#EXTINF:-1 tvg-id=\"slot\",Station\nhttps://example.org/live",
                "source"
            ).single().channelId
        )
        assertEquals(
            "m3u_23f7e79d160d76bd81831f426edf248966808d303991b4734d5a519a09761e20",
            PlaylistM3uCodec.parse(
                "#EXTINF:-1 tvg-id=\"音楽\",Station\nhttps://example.org/live",
                "世界"
            ).single().channelId
        )
    }
}
