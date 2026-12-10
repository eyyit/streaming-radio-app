package com.impostorlabs.streamingradio.playback

import org.junit.Assert.*
import org.junit.Test

class AutomotiveTextTest {
    private fun aac(
        bitrateKbps: Int = 128,
        sampleRateHz: Int = 44100,
        codecProfile: String? = null
    ) = DecodedAudioSpecs(
        channels = 2,
        sampleRateHz = sampleRateHz,
        bitrateKbps = bitrateKbps,
        formatName = "AAC",
        codecProfile = codecProfile
    )

    private fun mp348k() = DecodedAudioSpecs(
        channels = 2,
        sampleRateHz = 48_000,
        bitrateKbps = 0,
        formatName = "MP3"
    )

    @Test fun bitrateOffGivesSongAndArtistDedicatedUnclippedLinesAndStationOnLineThree() {
        val lines = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Don't Stop What You're Doing (feat. Lil' Kim)",
            artist = "Puff Daddy & The Family, Lil' Kim",
            album = null,
            quality = mp348k(),
            collection = "All stations",
            artworkLoading = false,
            playMode = "",
            showAudioQuality = false
        )
        assertEquals("Don't Stop What You're Doing (feat. Lil' Kim)", lines.title)
        assertEquals("Puff Daddy & The Family, Lil' Kim", lines.subtitle)
        assertEquals("Nova Hip-Hop · All stations", lines.description)
    }

    @Test fun bitrateOffProtectsPlayModeWhenStationAndPlaylistAreLong() {
        val normal = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Rules",
            artist = "Wu-Tang Clan",
            album = null,
            quality = mp348k(),
            collection = "All stations",
            artworkLoading = false,
            playMode = "Shuffle",
            showAudioQuality = false
        )
        assertEquals("Nova Hip-Hop · All stations · Shuffle", normal.description)

        val longNames = AutomotiveText.playback(
            station = "Very Long Community Underground Hip-Hop Radio",
            title = "Rules",
            artist = "Wu-Tang Clan",
            album = null,
            quality = mp348k(),
            collection = "My Extra Long Custom Imported Playlist Name",
            artworkLoading = false,
            playMode = "Shuffle",
            showAudioQuality = false
        )
        assertTrue(
            "Description must stay within locked budget: ${longNames.description}",
            longNames.description.length <= 38
        )
        assertTrue(longNames.description.endsWith(" · Shuffle"))
        assertTrue(longNames.description.contains("…"))
    }

    @Test fun bitrateOnUsesSlashCodecAndBalancesArtistAndStationOnLineTwo() {
        val photo1 = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Rules (feat. RZA, Ghostface Killah)",
            artist = "Wu-Tang Clan",
            album = null,
            quality = mp348k(),
            collection = "All stations",
            artworkLoading = false,
            playMode = "Shuffle",
            showAudioQuality = true
        )
        assertEquals("Wu-Tang Clan · Nova Hip-Hop", photo1.subtitle)
        assertEquals("MP3/48 kHz · All stations · Shuffle", photo1.description)

        val photo2 = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Who Dat (Explicit Version)",
            artist = "Jeff \"J.T. Money\" Tompkins",
            album = null,
            quality = mp348k(),
            collection = "All stations",
            artworkLoading = false,
            playMode = "",
            showAudioQuality = true
        )
        assertTrue(photo2.subtitle.length <= 36)
        assertTrue(photo2.subtitle.endsWith(" · Nova Hip-Hop"))
        assertTrue(photo2.subtitle.startsWith("Jeff \"J.T. Money\""))
        assertEquals("MP3/48 kHz · All stations", photo2.description)

        val photo3 = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Don't Stop What You're Doing (feat. Lil' Kim)",
            artist = "Puff Daddy & The Family, Lil' Kim",
            album = null,
            quality = mp348k(),
            collection = "All stations",
            artworkLoading = false,
            playMode = "Shuffle",
            showAudioQuality = true
        )
        assertTrue(photo3.subtitle.length <= 36)
        assertTrue(photo3.subtitle.endsWith(" · Nova Hip-Hop"))
        assertTrue(photo3.subtitle.startsWith("Puff Daddy"))
        assertEquals("MP3/48 kHz · All stations · Shuffle", photo3.description)
    }

    @Test fun loadingArtworkOwnsOnlyTheDescriptionLine() {
        val offLoading = AutomotiveText.playback(
            "Station", "Song", "Artist", null, aac(), "Favorites", true,
            showAudioQuality = false
        )
        assertEquals("Loading artwork…", offLoading.description)
        assertEquals("Artist", offLoading.subtitle)
        assertEquals("Song", offLoading.title)

        val onLoading = AutomotiveText.playback(
            "Station", "Song", "Artist", null, aac(), "Favorites", true,
            showAudioQuality = true
        )
        assertEquals("Loading artwork…", onLoading.description)
        assertEquals("Artist · Station", onLoading.subtitle)
        assertEquals("Song", onLoading.title)
    }

    @Test fun nativeDescriptionLeadsWithDetectedAacProfileSlashBitrateWhenQualityShown() {
        for (profile in listOf("AAC-LC", "HE-AAC", "HE-AAC v2", "AAC-LC (HE-AAC inferred)")) {
            val quality = aac(bitrateKbps = 48, codecProfile = profile)
            val lines = AutomotiveText.playback(
                "Station", "Song", "Artist", null, quality, "Long playlist",
                showAudioQuality = true
            )
            assertEquals("Song", lines.title)
            assertTrue(
                "Expected $profile/48 kbps prefix, got: ${lines.description}",
                lines.description.startsWith("$profile/48 kbps")
            )
        }
    }

    @Test fun collectionStillAppearsBeforeQualityIsKnownAndOmitsDuplicateStation() {
        val offLines = AutomotiveText.playback(
            "Station", null, null, null, null, "All stations", false,
            showAudioQuality = false
        )
        assertEquals("Station", offLines.title)
        assertEquals("", offLines.subtitle)
        assertEquals("All stations", offLines.description)

        val onLines = AutomotiveText.playback(
            "Station", null, null, null, null, "All stations", false,
            showAudioQuality = true
        )
        assertEquals("Station", onLines.title)
        assertEquals("", onLines.subtitle)
        assertEquals("All stations", onLines.description)
    }

    @Test fun unknownQualityNeverClaimsZeroOrInventedBitrate() {
        val quality = DecodedAudioSpecs(
            channels = 0,
            sampleRateHz = 0,
            bitrateKbps = 0,
            formatName = ""
        )
        val text = AutomotiveText.playback(
            "Talk station", null, null, null, quality,
            showAudioQuality = true
        )
        assertEquals("Talk station", text.title)
        assertFalse(text.subtitle.contains("0 kbps"))
        assertEquals("Audio", text.description)
    }

    @Test fun absentQualityLeavesDescriptionEmptyWhenNoTrackOrCollection() {
        val text = AutomotiveText.playback("Talk station", null, null, null, null)
        assertEquals("Talk station", text.title)
        assertEquals("", text.subtitle)
        assertEquals("", text.description)
    }

    @Test fun legacyPhoneLayoutRemainsUnchangedWhenCompactAutomotiveLayoutIsDisabled() {
        val text = AutomotiveText.playback(
            station = "Nova Hip-Hop",
            title = "Still D.R.E.",
            artist = "Dr. Dre",
            album = null,
            quality = aac(bitrateKbps = 256, sampleRateHz = 48000),
            collection = "All stations",
            artworkLoading = false,
            playMode = "",
            showAudioQuality = false,
            compactAutomotiveLayout = false
        )
        assertEquals("Still D.R.E.", text.title)
        assertEquals("Dr. Dre · Still D.R.E.", text.subtitle)
        assertEquals("AAC · 256 kbps · All stations", text.description)
    }
}
