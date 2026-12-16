package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class NowPlayingMetadataTest {
    private lateinit var context: Context
    private lateinit var prefs: AppPreferences
    private lateinit var composer: SessionMetadataComposer

    private val station = RadioStation(
        channelId = "metadata-test",
        title = "Harbor Radio",
        streamUri = "https://radio.example/live",
        category = "  Alternative  "
    )
    private val announcement = ProgramAnnouncement.parse("Northbound - Afterglow")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs = AppPreferences(context)
        composer = SessionMetadataComposer(context, prefs)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun recording(
        title: String? = "Catalog Title",
        artist: String? = "Catalog Artist",
        album: String? = "Night Signals",
        year: Int? = 1987
    ) = TrackArtworkResolver.RecordingMeta(
        coverUrl = "https://images.example/cover.jpg",
        recordingTitle = title,
        artistCredit = artist,
        releaseTitle = album,
        releaseYear = year,
        lengthMs = 240_000L
    )

    private fun compose(
        now: ProgramAnnouncement? = announcement,
        meta: TrackArtworkResolver.RecordingMeta? = recording(),
        specs: DecodedAudioSpecs? = DecodedAudioSpecs(2, 48_000, 96, "AAC", "AAC-LC"),
        collection: String? = "Evening Mix",
        diagnostic: Boolean = false
    ): MediaMetadata = composer.composeNowPlayingMetadata(
        station = station,
        announcement = now,
        recordingMeta = meta,
        audioSpecs = specs,
        trackArtworkUri = Uri.parse("content://test.artwork/track/cover.jpg"),
        collectionName = collection,
        diagnosticMode = diagnostic
    )

    @Test
    fun spacedSeparatorsSplitPerformerAndTitle() {
        listOf("-", "–", "—", "|", "/").forEach { separator ->
            val raw = "Northbound $separator Afterglow"
            val parsed = ProgramAnnouncement.parse(raw)

            assertEquals(raw, parsed.rawText)
            assertEquals("Northbound", parsed.performer)
            assertEquals("Afterglow", parsed.trackTitle)
            assertTrue(parsed.isMusicTrack)
            assertFalse(parsed.isCommercial)
            assertFalse(parsed.isStationBanner)
            assertFalse(parsed.isSignalingToken)
        }
    }

    @Test
    fun onlyTheFirstSpacedSeparatorSplitsTheAnnouncement() {
        val parsed = ProgramAnnouncement.parse("North-bound - After-glow - Live — Encore")

        assertEquals("North-bound", parsed.performer)
        assertEquals("After-glow - Live — Encore", parsed.trackTitle)
        assertTrue(parsed.isMusicTrack)
    }

    @Test
    fun separatorsWithoutWhitespaceOnBothSidesProduceStationBanners() {
        listOf(
            "Northbound-Afterglow",
            "Northbound–Afterglow",
            "Northbound—Afterglow",
            "Northbound -Afterglow",
            "Northbound- Afterglow"
        ).forEach { raw ->
            val parsed = ProgramAnnouncement.parse(raw)

            assertEquals(raw, parsed.rawText)
            assertNull(parsed.performer)
            assertNull(parsed.trackTitle)
            assertTrue(parsed.isStationBanner)
            assertFalse(parsed.isMusicTrack)
        }
    }

    @Test
    fun unicodeWhitespaceIsNormalizedAndQuotesArePreserved() {
        val parsed = ProgramAnnouncement.parse(
            " \t'North\u00a0 Bound' - \"After\u2003Glow\" \n"
        )

        assertEquals("'North Bound' - \"After Glow\"", parsed.rawText)
        assertEquals("'North Bound'", parsed.performer)
        assertEquals("\"After Glow\"", parsed.trackTitle)
        assertTrue(parsed.isMusicTrack)
    }

    @Test
    fun placeholdersUrlsAndNumericTokensAreSignalingAnnouncements() {
        listOf<String?>(
            null, "", " \t\n", "-", "...", "…", "UNKNOWN", "live", "stream",
            "https://radio.example/live", "www.radio.example", "radio.example/live",
            "0x1a2b", "123456", "abcdef"
        ).forEach { raw ->
            val parsed = ProgramAnnouncement.parse(raw)

            assertTrue(raw.orEmpty(), parsed.isSignalingToken)
            assertFalse(parsed.isMusicTrack)
            assertFalse(parsed.isCommercial)
            assertFalse(parsed.isStationBanner)
            assertNull(parsed.performer)
            assertNull(parsed.trackTitle)
        }
    }

    @Test
    fun commercialWordsAreClassifiedBeforeTrackSplitting() {
        listOf(
            "Advertisement",
            "COMMERCIAL - Sponsor",
            "Ad break",
            "Spot | Sponsor",
            "Sponsored by Local Shop",
            "Promo - Sponsor",
            "Northbound - Commercial Love"
        ).forEach { raw ->
            val parsed = ProgramAnnouncement.parse(raw)

            assertTrue(raw, parsed.isCommercial)
            assertFalse(parsed.isMusicTrack)
            assertFalse(parsed.isSignalingToken)
            assertFalse(parsed.isStationBanner)
            assertNull(parsed.performer)
            assertNull(parsed.trackTitle)
        }
        assertTrue(ProgramAnnouncement.parse("Northbound - Spotlights").isMusicTrack)
    }

    @Test
    fun unsplitTextIsAStationBannerAndInvalidTrackPartsDoNotMakeMusic() {
        listOf(
            "Harbor Radio all day",
            "STREAM_START",
            "Northbound - unknown",
            "unknown - Afterglow",
            "Northbound - https://radio.example",
            "Northbound - !!!"
        ).forEach { raw ->
            val parsed = ProgramAnnouncement.parse(raw)

            assertTrue(raw, parsed.isStationBanner)
            assertFalse(parsed.isMusicTrack)
            assertNull(parsed.performer)
            assertNull(parsed.trackTitle)
        }
    }

    @Test
    fun meaningfulVersionSuffixesRemainInTrackTitles() {
        listOf("(Live)", "[Acoustic]", "{Remix}").forEach { suffix ->
            val parsed = ProgramAnnouncement.parse("Northbound - Afterglow $suffix")

            assertEquals("Afterglow $suffix", parsed.trackTitle)
            assertTrue(parsed.isMusicTrack)
        }
    }

    @Test
    fun musicRequiresBothFieldsAndNoExclusionFlags() {
        assertTrue(announcement.isMusicTrack)

        listOf(
            announcement.copy(performer = null),
            announcement.copy(performer = " \t"),
            announcement.copy(trackTitle = null),
            announcement.copy(trackTitle = "\n"),
            announcement.copy(isCommercial = true),
            announcement.copy(isStationBanner = true),
            announcement.copy(isSignalingToken = true)
        ).forEach {
            assertFalse(it.toString(), it.isMusicTrack)
        }
    }

    @Test
    fun trackLinesPreferCleanCatalogFieldsAndAppendReleaseYearToArtist() {
        assertEquals(
            TrackDisplayLines("Catalog Title", "Catalog Artist · 1987"),
            SessionMetadataComposer.formatTrackLines(
                announcement,
                recording(
                    title = "  Catalog\u00a0 Title ",
                    artist = " Catalog\u2003Artist "
                ),
                showReleaseYear = true
            )
        )
    }

    @Test
    fun missingCatalogFieldsFallBackIndependentlyToBroadcastFields() {
        assertEquals(
            TrackDisplayLines("Afterglow", "Northbound"),
            SessionMetadataComposer.formatTrackLines(announcement, null, true)
        )
        assertEquals(
            TrackDisplayLines("Afterglow", "Catalog Artist · 1987"),
            SessionMetadataComposer.formatTrackLines(
                announcement, recording(title = " \t"), true
            )
        )
        assertEquals(
            TrackDisplayLines("Catalog Title", "Northbound · 1987"),
            SessionMetadataComposer.formatTrackLines(
                announcement, recording(artist = null), true
            )
        )
    }

    @Test
    fun hidingReleaseYearKeepsCatalogTitleAndArtist() {
        assertEquals(
            TrackDisplayLines("Catalog Title", "Catalog Artist"),
            SessionMetadataComposer.formatTrackLines(
                announcement, recording(), showReleaseYear = false
            )
        )
    }

    @Test
    fun onlyYearsWithinTheInclusiveSupportedRangeAreDisplayed() {
        listOf<Int?>(null, -1, 0, 1899, 2101).forEach { year ->
            assertEquals(
                TrackDisplayLines("Catalog Title", "Catalog Artist"),
                SessionMetadataComposer.formatTrackLines(
                    announcement, recording(year = year), true
                )
            )
        }
        listOf(1900, 2100).forEach { year ->
            assertEquals(
                TrackDisplayLines("Catalog Title", "Catalog Artist · $year"),
                SessionMetadataComposer.formatTrackLines(
                    announcement, recording(year = year), true
                )
            )
        }
    }

    @Test
    fun commercialsAndBannersRetainTheirRawTextAndIgnoreCatalogData() {
        listOf("Commercial break: Sponsor", "Harbor Radio all day", "Afterglow")
            .forEach { raw ->
                assertEquals(
                    TrackDisplayLines(raw, isMuted = true),
                    SessionMetadataComposer.formatTrackLines(
                        ProgramAnnouncement.parse("  $raw  "), recording(), true
                    )
                )
            }
    }

    @Test
    fun nullAndSignalingAnnouncementsProduceEmptyMutedLines() {
        listOf(null, ProgramAnnouncement.parse(""), ProgramAnnouncement.parse("0x1234"))
            .forEach { now ->
                assertEquals(
                    TrackDisplayLines(isMuted = true),
                    SessionMetadataComposer.formatTrackLines(now, recording(), true)
                )
            }
    }

    @Test
    fun composedMetadataUsesCatalogFieldsQualityExtrasAndSuppliedArtwork() {
        val metadata = compose()

        assertEquals("Catalog Title", metadata.title.toString())
        assertEquals("Catalog Title", metadata.displayTitle.toString())
        assertEquals("Catalog Artist", metadata.artist.toString())
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Catalog Artist · 1987"
            else "Catalog Artist",
            metadata.subtitle.toString()
        )
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Night Signals" else "Harbor Radio · Night Signals",
            metadata.albumTitle.toString()
        )
        assertEquals("Alternative", metadata.genre.toString())
        assertEquals(1987, metadata.releaseYear)
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Harbor Radio · Evening Mix"
            else "Harbor Radio · Night Signals",
            metadata.description.toString()
        )
        assertEquals(
            Uri.parse("content://test.artwork/track/cover.jpg"),
            metadata.artworkUri
        )
        assertEquals(MediaMetadata.MEDIA_TYPE_RADIO_STATION, metadata.mediaType)
        assertEquals(false, metadata.isBrowsable)
        assertEquals(true, metadata.isPlayable)

        val extras = requireNotNull(metadata.extras)
        assertEquals("Harbor Radio", extras.getString(SessionMetadataComposer.EXTRA_STATION))
        assertEquals(96, extras.getInt(SessionMetadataComposer.EXTRA_BITRATE_KBPS))
        assertEquals(
            "AAC-LC · 96 kbps",
            extras.getString(SessionMetadataComposer.EXTRA_STREAM_QUALITY)
        )
    }

    @Test
    fun showReleaseYearPreferenceChangesSubtitleAndReleaseYearOnly() {
        prefs.showReleaseYear = true
        assertEquals(1987, compose().releaseYear)

        prefs.showReleaseYear = false
        val metadata = compose()

        assertNull(metadata.releaseYear)
        assertEquals(
            "Catalog Artist",
            metadata.subtitle.toString()
        )
        assertEquals("Catalog Title", metadata.title.toString())
        assertEquals("Catalog Artist", metadata.artist.toString())
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Night Signals" else "Harbor Radio · Night Signals",
            metadata.albumTitle.toString()
        )
        assertFalse(AppPreferences(context).showReleaseYear)
    }

    @Test
    fun composedMetadataRejectsOutOfRangeYears() {
        listOf<Int?>(null, 1899, 2101).forEach { year ->
            val metadata = compose(meta = recording(year = year))
            assertNull(metadata.releaseYear)
            assertEquals(
                "Catalog Artist",
                metadata.subtitle.toString()
            )
        }
    }

    @Test
    fun automotiveShowAudioQualityToggleSwitchesBetweenStationAndCodecLayouts() {
        if (!BuildConfig.IS_AUTOMOTIVE) return
        prefs.showReleaseYear = false
        prefs.showAudioQuality = false

        val qualityOff = compose()
        assertEquals("Catalog Title", qualityOff.displayTitle.toString())
        assertEquals("Catalog Artist", qualityOff.subtitle.toString())
        assertEquals("Harbor Radio · Evening Mix", qualityOff.description.toString())

        prefs.showAudioQuality = true
        val qualityOn = compose()
        assertEquals("Catalog Title", qualityOn.displayTitle.toString())
        assertEquals("Catalog Artist · Harbor Radio", qualityOn.subtitle.toString())
        assertEquals("AAC-LC/96 kbps · Evening Mix", qualityOn.description.toString())
    }

    @Test
    fun diagnosticDescriptionUsesPlatformDetailButQualityExtraStaysCompact() {
        val metadata = compose(diagnostic = true)
        val expectedDescription = if (BuildConfig.IS_AUTOMOTIVE) {
            "Harbor Radio · Evening Mix"
        } else {
            "Harbor Radio · Night Signals"
        }

        assertEquals(expectedDescription, metadata.description.toString())
        assertEquals(
            "AAC-LC · 96 kbps",
            requireNotNull(metadata.extras)
                .getString(SessionMetadataComposer.EXTRA_STREAM_QUALITY)
        )
    }

    @Test
    fun missingCatalogFieldsUseBroadcastAndCollectionFallbacks() {
        val metadata = compose(meta = recording(title = null, artist = " ", album = "\t"))

        assertEquals("Afterglow", metadata.title.toString())
        assertEquals("Northbound", metadata.artist.toString())
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Evening Mix" else "Harbor Radio",
            metadata.albumTitle.toString()
        )

        val withoutCollection = compose(meta = null, collection = " ")
        assertEquals("Afterglow", withoutCollection.title.toString())
        assertEquals("Northbound", withoutCollection.artist.toString())
        assertEquals("Harbor Radio", withoutCollection.albumTitle.toString())
        assertNull(withoutCollection.releaseYear)
    }

    @Test
    fun nonMusicMetadataIgnoresCatalogTitleArtistAlbumAndYear() {
        val metadata = compose(now = ProgramAnnouncement.parse("Commercial break: Sponsor"))

        assertEquals("Commercial break: Sponsor", metadata.title.toString())
        assertEquals("Harbor Radio", metadata.artist.toString())
        assertEquals(
            if (BuildConfig.IS_AUTOMOTIVE) "Evening Mix" else "Harbor Radio",
            metadata.albumTitle.toString()
        )
        assertNull(metadata.releaseYear)
    }

    @Test
    fun absentAnnouncementFallsBackToStationAndAbsentSpecsOmitQualityExtras() {
        listOf(false, true).forEach { diagnostic ->
            val metadata = compose(
                now = null,
                specs = null,
                collection = null,
                diagnostic = diagnostic
            )

            assertEquals("Harbor Radio", metadata.title.toString())
            assertEquals("Harbor Radio", metadata.displayTitle.toString())
            assertEquals("Harbor Radio", metadata.artist.toString())
            assertEquals("Harbor Radio", metadata.albumTitle.toString())
            assertEquals(
                if (BuildConfig.IS_AUTOMOTIVE) "" else "Harbor Radio",
                metadata.description.toString()
            )
            assertNull(metadata.releaseYear)

            val extras = requireNotNull(metadata.extras)
            assertFalse(extras.containsKey(SessionMetadataComposer.EXTRA_BITRATE_KBPS))
            assertFalse(extras.containsKey(SessionMetadataComposer.EXTRA_STREAM_QUALITY))
        }
    }

    @Test
    fun sampleRateQualityIsPublishedWithoutInventingABitrateExtra() {
        val metadata = compose(specs = DecodedAudioSpecs(2, 44_100, 0, "FLAC"))
        val extras = requireNotNull(metadata.extras)

        assertFalse(extras.containsKey(SessionMetadataComposer.EXTRA_BITRATE_KBPS))
        assertEquals(
            "FLAC · 44.1 kHz",
            extras.getString(SessionMetadataComposer.EXTRA_STREAM_QUALITY)
        )
    }

    @Test
    fun dashDividerTakesPrecedenceOverSlashAndStationSelfBannerIsRecognized() {
        val slashArtist = ProgramAnnouncement.parse("Shimza / AR/CO - Miracle")
        assertTrue(slashArtist.isMusicTrack)
        assertEquals("Shimza / AR/CO", slashArtist.performer)
        assertEquals("Miracle", slashArtist.trackTitle)

        val selfBanner = ProgramAnnouncement.parse("Harbor Radio - All Day Hits", stationName = "Harbor Radio")
        assertTrue(selfBanner.isStationBanner)
        assertFalse(selfBanner.isMusicTrack)

        val placeholder = ProgramAnnouncement.parse("Now playing info goes here")
        assertTrue(placeholder.isSignalingToken)

        val metadata = compose()
        assertEquals("Harbor Radio", metadata.station.toString())
        val extras = requireNotNull(metadata.extras)
        assertEquals("Harbor Radio", extras.getString(SessionMetadataComposer.EXTRA_STATION_NAME))
        assertEquals("AAC", extras.getString(SessionMetadataComposer.EXTRA_CODEC))
        assertEquals(48_000, extras.getInt(SessionMetadataComposer.EXTRA_SAMPLE_RATE_HZ))
        assertEquals(2, extras.getInt(SessionMetadataComposer.EXTRA_CHANNELS))
    }
}
