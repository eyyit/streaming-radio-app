package com.impostorlabs.streamingradio.data

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryLogoLookupTest {
    @Test fun artworkParserKeepsLogoAlternativesBeforeStreamMerge() {
        val records = """
            [
              {"name":"Nova Soul","url_resolved":"https://stream.example/a","favicon":"","bitrate":256,"votes":20},
              {"name":"Nova Soul","url_resolved":"https://stream.example/b","favicon":"https://logos.example/nova.png","bitrate":256,"votes":18},
              {"name":"Nova Soul mirror","url_resolved":"https://stream.example/a","favicon":"https://logos.example/alternate.png","bitrate":128,"votes":10},
              {"name":"Nova Soul copy","url_resolved":"https://stream.example/c","favicon":"https://logos.example/nova.png","bitrate":64,"votes":8}
            ]
        """.trimIndent()

        val logos = DirectoryLookupClient.parseArtwork(records)

        assertEquals(
            listOf("https://logos.example/nova.png", "https://logos.example/alternate.png"),
            logos.map { it.url }
        )
        assertEquals("https://stream.example/b", logos.first().stream)
    }

    @Test fun emptyAndMissingFaviconResponsesHaveNoLogoCandidates() {
        assertTrue(DirectoryLookupClient.parseArtwork("[]").isEmpty())
        assertTrue(
            DirectoryLookupClient.parseArtwork(
                """[{"name":"Nova Soul","url_resolved":"https://stream.example/a","favicon":""}]"""
            ).isEmpty()
        )
    }

    @Test fun firstImageOccurrenceReservesItsNormalizedUrlBeforeStationValidation() {
        val records = """
            [
              {"name":" ","url":"https://stream.example/a","favicon":"https://logos.example/folder/../one.png"},
              {"name":"Later name","url":"https://stream.example/b","favicon":"https://logos.example/one.png"},
              {"name":"Invalid stream","url_resolved":"invalid","favicon":"https://logos.example/two.png"},
              {"name":"Later stream","url":"https://stream.example/c","favicon":"https://logos.example/two.png"},
              {"name":"Accepted","url":"https://stream.example/d","favicon":"https://logos.example/three.png"}
            ]
        """.trimIndent()

        assertEquals(
            listOf("https://logos.example/three.png"),
            DirectoryLookupClient.parseArtwork(records).map { it.url }
        )
    }

    @Test fun trimsFieldsPreservesResolvedAddressSpellingAndBoundsVotes() {
        val records = """
            [
              null,
              7,
              {"name":" First ","url_resolved":" https://stream.example/a/../live ","url":"https://stream.example/fallback","favicon":" https://logos.example/a/../first.png ","votes":-4},
              {"name":"Second","url_resolved":" ","url":" https://stream.example/second ","favicon":"https://logos.example/second.png"},
              {"name":"Rejected","url_resolved":"invalid","url":"https://stream.example/fallback","favicon":"https://logos.example/rejected.png"}
            ]
        """.trimIndent()

        assertEquals(
            listOf(
                DirectoryLookupClient.DirectoryLogo(
                    url = "https://logos.example/first.png",
                    name = "First",
                    stream = "https://stream.example/a/../live",
                    votes = 0
                ),
                DirectoryLookupClient.DirectoryLogo(
                    url = "https://logos.example/second.png",
                    name = "Second",
                    stream = "https://stream.example/second",
                    votes = 0
                )
            ),
            DirectoryLookupClient.parseArtwork(records)
        )
    }

    @Test fun invalidResponseEnvelopeIsAnErrorRatherThanAnEmptySuccess() {
        assertThrows(JSONException::class.java) {
            DirectoryLookupClient.parseArtwork("""{"stations":[]}""")
        }
    }

    @Test fun endpointSnapshotUsesHealthyTlsMirrorsFirst() {
        assertEquals(
            listOf(
                "https://all.api.radio-browser.info",
                "https://de1.api.radio-browser.info",
                "https://de2.api.radio-browser.info"
            ),
            DirectoryLookupClient.endpointSnapshot()
        )
    }
}
