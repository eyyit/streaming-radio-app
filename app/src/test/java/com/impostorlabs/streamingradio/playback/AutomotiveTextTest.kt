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

    @Test fun loadingArtworkOwnsOnlyTheDescriptionLine() {
        val lines = AutomotiveText.playback(
            "Station", "Song", "Artist", null, aac(), "Favorites", true
        )
        assertEquals("Loading artwork…", lines.description)
        assertEquals("Artist · Song", lines.subtitle)
        assertEquals("Song", lines.title)
    }

    @Test fun completedArtworkRestoresCollectionAndQualityOnce() {
        val lines = AutomotiveText.playback(
            "Station", "Song", "Artist", null, aac(), "Favorites", false
        )
        assertEquals("AAC · 128 kbps · Favorites", lines.description)
    }

    @Test fun nativeDescriptionLeadsWithTheDetectedAacProfile() {
        for (profile in listOf("AAC-LC", "HE-AAC", "HE-AAC v2", "AAC-LC (HE-AAC inferred)")) {
            val quality = aac(bitrateKbps = 48, codecProfile = profile)
            val lines = AutomotiveText.playback(
                "Station", "Song", "Artist", null, quality, "Long playlist"
            )
            assertEquals("Song", lines.title)
            assertEquals("$profile · 48 kbps · Long playlist", lines.description)
        }
    }

    @Test fun collectionStillAppearsBeforeQualityIsKnown() {
        val lines = AutomotiveText.playback(
            "Station", null, null, null, null, "All stations", false
        )
        assertEquals("All stations", lines.description)
    }

    @Test fun unnamedTrackStillNamesItsStation() {
        val text = AutomotiveText.playback("Radio Nova", "", null, null, null)
        assertEquals("Radio Nova", text.title)
        assertEquals("", text.subtitle)
    }

    @Test fun trackStationAndQualityRemainAvailableToHostAndCluster() {
        val text = AutomotiveText.playback(
            "Radio Nova", "Coastal Glow", "Silver Lantern", "Harbor Lights", aac()
        )
        assertEquals("Coastal Glow", text.title)
        assertEquals("Silver Lantern · Coastal Glow", text.subtitle)
        assertEquals("AAC · 128 kbps", text.description)
    }

    @Test fun unknownQualityNeverClaimsZeroOrInventedBitrate() {
        val quality = DecodedAudioSpecs(
            channels = 0,
            sampleRateHz = 0,
            bitrateKbps = 0,
            formatName = ""
        )
        val text = AutomotiveText.playback("Talk station", null, null, null, quality)
        assertEquals("Talk station", text.title)
        assertFalse(text.subtitle.contains("0 kbps"))
        assertEquals("Audio", text.description)
    }

    @Test fun absentQualityLeavesDescriptionEmpty() {
        val text = AutomotiveText.playback("Talk station", null, null, null, null)
        assertEquals("", text.description)
    }

    @Test fun playbackDoesNotRepeatTechnicalDetailsOrStation() {
        val text = AutomotiveText.playback(
            "Nova Hip-Hop", "Still D.R.E.", "Dr. Dre", null,
            aac(bitrateKbps = 256, sampleRateHz = 48000)
        )
        assertEquals("Dr. Dre · Still D.R.E.", text.subtitle)
        assertEquals("AAC · 256 kbps", text.description)
    }

    @Test fun playModeAppearsInDescriptionUnlessLoadingArtwork() {
        val withMode = AutomotiveText.playback(
            "Radio Nova", "Song", "Artist", null, aac(), "All stations", false, "Shuffle"
        )
        assertEquals("AAC · 128 kbps · All stations · Shuffle", withMode.description)

        val loading = AutomotiveText.playback(
            "Radio Nova", "Song", "Artist", null, aac(), "All stations", true, "Shuffle"
        )
        assertEquals("Loading artwork…", loading.description)
    }
}
