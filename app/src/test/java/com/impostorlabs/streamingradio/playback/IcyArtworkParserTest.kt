package com.impostorlabs.streamingradio.playback

import com.impostorlabs.streamingradio.net.SafeHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IcyArtworkParserTest {
    @Test fun parsesTitleArtworkAndCaseInsensitiveKeys() {
        val update = IcyArtworkParser.parse(
            "sTrEaMtItLe='Björk — Jóga';STREAMARTWORK='https://art.example/a.jpg'"
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertEquals("Björk — Jóga", update.title)
        assertEquals("https://art.example/a.jpg", update.artworkUrl)
    }

    @Test fun quotedUrlMayContainQuerySemicolons() {
        val update = IcyArtworkParser.parse(
            "StreamArtwork=\"https://art.example/a.jpg?x=1;y=2\";StreamTitle='Song'"
        )
        assertEquals("https://art.example/a.jpg?x=1;y=2", update.artworkUrl)
        assertEquals("Song", update.title)
    }

    @Test fun explicitEmptyAndAbsentRemainDistinct() {
        val empty = IcyArtworkParser.parse("StreamTitle='';StreamArtwork='' ")
        assertTrue(empty.hasTitle)
        assertTrue(empty.hasArtwork)
        assertEquals("", empty.title)
        assertEquals("", empty.artworkUrl)
        val absent = IcyArtworkParser.parse("StreamUrl='https://radio.example/live'")
        assertFalse(absent.hasTitle)
        assertFalse(absent.hasArtwork)
        assertNull(absent.title)
        assertNull(absent.artworkUrl)
    }

    @Test fun doubleQuotedEmptyValuesAndOuterWhitespaceRemainExplicit() {
        val update = IcyArtworkParser.parse(
            "  StreamTitle = \"\" ; StreamArtwork = \"\" ; "
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertEquals("", update.title)
        assertEquals("", update.artworkUrl)
    }

    @Test fun whitespaceArtworkIsMalformedRatherThanAnExplicitClear() {
        for (value in listOf(" ", "\t", " \t ", "\u00a0")) {
            val update = IcyArtworkParser.parse("StreamArtwork='$value'")
            assertTrue(update.hasArtwork)
            assertNull(update.artworkUrl)
        }
    }

    @Test fun rejectsInvalidSchemesAndOverlongArtworkUrlButKeepsTagPresence() {
        for (url in listOf("javascript:alert(1)", "data:image/png;base64,AAAA", "//art.example/a.jpg")) {
            val update = IcyArtworkParser.parse("StreamArtwork='$url'")
            assertTrue(update.hasArtwork)
            assertNull(update.artworkUrl)
        }
        val longUrl = "https://art.example/" + "x".repeat(2040)
        val update = IcyArtworkParser.parse("StreamArtwork='$longUrl'")
        assertTrue(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun rejectsMalformedUrlAuthoritiesWithoutInventingClears() {
        val invalidUrls = listOf(
            "https://reader@art.example/a.jpg",
            "https://art.example:0/a.jpg",
            "https://art.example:65536/a.jpg",
            "https://art.example/a.jpg#fragment",
            "https:///a.jpg",
            "https://art.example/%broken",
            " https://art.example/a.jpg",
            "https://art.example/a.jpg ",
            "https://art.example/a b.jpg"
        )
        for (url in invalidUrls) {
            val update = IcyArtworkParser.parse("StreamArtwork='$url'")
            assertTrue(url, update.hasArtwork)
            assertNull(url, update.artworkUrl)
        }
    }

    @Test fun oversizedOrMalformedMetadataDoesNotInventValues() {
        val oversized = IcyArtworkParser.parse("StreamTitle='ok';" + "x".repeat(4080))
        assertFalse(oversized.hasTitle)
        assertFalse(oversized.hasArtwork)
        val malformed = IcyArtworkParser.parse("StreamArtwork='https://art.example/broken")
        assertTrue(malformed.hasArtwork)
        assertNull(malformed.artworkUrl)
        assertNull(malformed.title)
    }

    @Test fun utf8ByteLimitsApplyEvenWhenCharacterCountsFit() {
        val oversizedBlock = IcyArtworkParser.parse(
            "StreamTitle='" + "é".repeat(2040) + "'"
        )
        assertFalse(oversizedBlock.hasTitle)
        assertFalse(oversizedBlock.hasArtwork)

        val oversizedUrl = "https://art.example/" + "é".repeat(1024)
        val update = IcyArtworkParser.parse("StreamArtwork='$oversizedUrl'")
        assertTrue(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun unquotedUnknownAndMalformedFieldsDoNotHideLaterTags() {
        val update = IcyArtworkParser.parse(
            "stationName='Guns N' Roses; live';durationMilliseconds=30000;" +
                "StreamArtwork='https://art.example/cover.jpg';StreamTitle='Song'"
        )
        assertTrue(update.hasArtwork)
        assertEquals("https://art.example/cover.jpg", update.artworkUrl)
        assertTrue(update.hasTitle)
        assertEquals("Song", update.title)

        val afterMalformedKnown = IcyArtworkParser.parse(
            "StreamArtwork=bad;StreamTitle='Song';StreamArtwork='https://art.example/ok.jpg'"
        )
        assertTrue(afterMalformedKnown.hasArtwork)
        assertEquals("https://art.example/ok.jpg", afterMalformedKnown.artworkUrl)
        assertEquals("Song", afterMalformedKnown.title)
    }

    @Test fun laterMalformedFieldsDoNotRetainEarlierExplicitClears() {
        val update = IcyArtworkParser.parse(
            "StreamTitle='';StreamArtwork='';StreamTitle=broken;StreamArtwork=broken;"
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertNull(update.title)
        assertNull(update.artworkUrl)

        val invalidUrl = IcyArtworkParser.parse(
            "StreamArtwork='';StreamArtwork='not a URL'"
        )
        assertTrue(invalidUrl.hasArtwork)
        assertNull(invalidUrl.artworkUrl)
    }

    @Test fun laterMalformedFieldsDoNotRetainEarlierValidValues() {
        val update = IcyArtworkParser.parse(
            "StreamTitle='Song';StreamArtwork='https://art.example/a.jpg';" +
                "StreamTitle=broken;StreamArtwork='https://art.example/broken"
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertNull(update.title)
        assertNull(update.artworkUrl)
    }

    @Test fun laterExplicitEmptyFieldsStillClearEarlierValues() {
        val update = IcyArtworkParser.parse(
            "StreamTitle='Song';StreamArtwork='https://art.example/a.jpg';" +
                "StreamTitle='';StreamArtwork='';"
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertEquals("", update.title)
        assertEquals("", update.artworkUrl)
    }

    @Test fun quotedPseudoFieldsRemainInsideTheirOwningValue() {
        val update = IcyArtworkParser.parse(
            """Name="StreamTitle='Injected';StreamArtwork='https://art.example/hidden.jpg';";StreamTitle='Real'"""
        )
        assertTrue(update.hasTitle)
        assertEquals("Real", update.title)
        assertFalse(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun malformedFieldRecoveryDoesNotPromoteQuotedPseudoFields() {
        val update = IcyArtworkParser.parse(
            """broken StreamArtwork="https://art.example/hidden.jpg;StreamTitle='Injected';";StreamTitle='Real'"""
        )
        assertTrue(update.hasTitle)
        assertEquals("Real", update.title)
        assertFalse(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun escapedSeparatorInMalformedValueDoesNotStartAField() {
        val update = IcyArtworkParser.parse(
            """Other=unquoted\;StreamArtwork='https://art.example/hidden.jpg';StreamTitle='Real'"""
        )
        assertTrue(update.hasTitle)
        assertEquals("Real", update.title)
        assertFalse(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun unterminatedUnknownQuoteDoesNotExposeNestedPseudoFields() {
        val update = IcyArtworkParser.parse(
            """Name="unterminated;StreamArtwork='https://art.example/hidden.jpg';"""
        )
        assertFalse(update.hasTitle)
        assertFalse(update.hasArtwork)
        assertNull(update.title)
        assertNull(update.artworkUrl)
    }

    @Test fun escapedQuotesBackslashesAndSemicolonsRemainWithinValues() {
        val update = IcyArtworkParser.parse(
            """StreamTitle="A \"quote\"; B \\ C";StreamArtwork='https://art.example/a.jpg?x=1\;y=2';"""
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertEquals("A \"quote\"; B \\ C", update.title)
        assertEquals("https://art.example/a.jpg?x=1;y=2", update.artworkUrl)

        val apostrophe = IcyArtworkParser.parse(
            """StreamTitle='Artist\'s; song';StreamArtwork='';"""
        )
        assertEquals("Artist's; song", apostrophe.title)
        assertEquals("", apostrophe.artworkUrl)
    }

    @Test fun escapedClosingQuoteWithoutRealTerminatorIsMalformed() {
        val update = IcyArtworkParser.parse(
            """StreamArtwork='https://art.example/a.jpg\'"""
        )
        assertTrue(update.hasArtwork)
        assertNull(update.artworkUrl)
    }

    @Test fun unknownEscapesDoNotSilentlyChangeTitleText() {
        val update = IcyArtworkParser.parse("""StreamTitle='Artist \q Song';""")
        assertEquals("Artist \\q Song", update.title)
    }

    @Test fun trailingIcyPaddingDoesNotInvalidateCompleteFields() {
        val update = IcyArtworkParser.parse(
            "StreamTitle='Song';StreamArtwork=''\u0000\u0000"
        )
        assertTrue(update.hasTitle)
        assertTrue(update.hasArtwork)
        assertEquals("Song", update.title)
        assertEquals("", update.artworkUrl)
    }

    @Test fun novaTrackAssetUrlsPassDownloadPolicy() {
        val assets = NovaProducerArtworkFixture.trackAssets()
        assertEquals(16, assets.size)
        for (asset in assets) {
            val update = IcyArtworkParser.parse(
                "StreamArtwork='${asset.url}'"
            )
            assertEquals(asset.url, update.artworkUrl)
            val checkedUrl = SafeHttp.checkedUrl(
                update.artworkUrl!!, false, StreamArtworkPolicy.allowedHosts
            ).toString()
            assertEquals(asset.url, checkedUrl)
            assertEquals(asset.host, SafeHttp.checkedUrl(
                update.artworkUrl, false, StreamArtworkPolicy.allowedHosts
            ).host)
        }
    }

    @Test fun unrelatedTagsIncludingStreamUrlDoNotBecomeArtwork() {
        val update = IcyArtworkParser.parse(
            "StreamUrl='https://radio.example/cover.jpg';Name='station';Genre='jazz'"
        )
        assertFalse(update.hasArtwork)
        assertFalse(update.hasTitle)
        assertNull(update.artworkUrl)
        assertNull(update.title)
    }
}
