package com.impostorlabs.streamingradio.playback

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StreamFormatQualityTest {
    private fun format(
        mime: String? = null,
        codecs: String? = null,
        averageBitrate: Int = -1,
        peakBitrate: Int = -1,
        sampleRate: Int = -1,
        channels: Int = -1
    ): Format = Format.Builder()
        .setSampleMimeType(mime)
        .setCodecs(codecs)
        .setAverageBitrate(averageBitrate)
        .setPeakBitrate(peakBitrate)
        .setSampleRate(sampleRate)
        .setChannelCount(channels)
        .build()

    private fun specs(
        format: Format?,
        headerBitrateKbps: Int? = null
    ): DecodedAudioSpecs = requireNotNull(
        DecodedAudioSpecs.fromExoFormat(format, headerBitrateKbps)
    )

    @Test
    fun mp3MimeAndCodecIdentifiersAreRecognized() {
        listOf("audio/mpeg", "audio/mp3").forEach { mime ->
            assertEquals(
                DecodedAudioSpecs(0, 0, 0, "MP3"),
                DecodedAudioSpecs.fromExoFormat(format(mime = mime))
            )
        }
        listOf("mp3", "mp4a.40.34", "mp4a.6b", " MP3 ").forEach { codecs ->
            assertEquals(
                codecs,
                DecodedAudioSpecs(0, 0, 0, "MP3"),
                DecodedAudioSpecs.fromExoFormat(format(codecs = codecs))
            )
        }
    }

    @Test
    fun aacMimeWithoutProfileDoesNotInventOneAndAacpIdentifiesHeAac() {
        listOf("audio/mp4a-latm", "audio/aac").forEach { mime ->
            assertEquals(
                DecodedAudioSpecs(0, 0, 0, "AAC"),
                DecodedAudioSpecs.fromExoFormat(format(mime = mime))
            )
        }
        assertEquals(
            DecodedAudioSpecs(0, 0, 0, "AAC", "HE-AAC"),
            DecodedAudioSpecs.fromExoFormat(format(mime = "audio/aacp"))
        )
        assertEquals(
            DecodedAudioSpecs(0, 0, 0, "AAC"),
            DecodedAudioSpecs.fromExoFormat(format(codecs = " AAC "))
        )
    }

    @Test
    fun recognizedAacProfilesAppearInSummaryAndTechnicalDetail() {
        mapOf(2 to "AAC-LC", 5 to "HE-AAC", 29 to "HE-AAC v2").forEach { (id, label) ->
            val result = specs(
                format(
                    codecs = "mp4a.40.$id",
                    averageBitrate = 96_000,
                    sampleRate = 48_000,
                    channels = 2
                )
            )

            assertEquals(DecodedAudioSpecs(2, 48_000, 96, "AAC", label), result)
            assertEquals("$label · 96 kbps", result.summaryLine())
            assertEquals(
                "AAC ($label) · 96 kbps · 48 kHz · Stereo",
                result.technicalDetail()
            )
        }
    }

    @Test
    fun commaSeparatedCodecTokensRecognizeAacProfilesCaseInsensitively() {
        listOf(
            "avc1.640028,mp4a.40.5",
            "avc1.640028, MP4A.40.5 "
        ).forEach { codecs ->
            assertEquals(
                DecodedAudioSpecs(0, 0, 0, "AAC", "HE-AAC"),
                DecodedAudioSpecs.fromExoFormat(format(codecs = codecs))
            )
        }
    }

    @Test
    fun unspecifiedAndNonExactProfileTokensKeepGenericAacIdentity() {
        listOf(
            "mp4a.40.1",
            "mp4a.40.23",
            "mp4a.40.39",
            "mp4a.40.42",
            "mp4a.40.99",
            "mp4a.40.5x",
            "mp4a.40.5.extra"
        ).forEach { codecs ->
            val result = specs(format(codecs = codecs))
            assertEquals("AAC", result.formatName)
            assertNull(codecs, result.codecProfile)
        }

        assertNull(DecodedAudioSpecs.fromExoFormat(format(codecs = "xmp4a.40.5")))
    }

    @Test
    fun supportedMimeFamiliesProduceTheirDisplayNames() {
        mapOf(
            "audio/flac" to "FLAC",
            "audio/x-flac" to "FLAC",
            "audio/opus" to "Opus",
            "audio/vorbis" to "Vorbis",
            "audio/alac" to "ALAC",
            "audio/ac3" to "AC-3",
            "audio/eac3" to "E-AC-3",
            "audio/wav" to "WAV",
            "audio/raw" to "PCM",
            "audio/pcm" to "PCM",
            "audio/ogg" to "Ogg"
        ).forEach { (mime, name) ->
            assertEquals(
                mime,
                DecodedAudioSpecs(0, 0, 0, name),
                DecodedAudioSpecs.fromExoFormat(format(mime = mime))
            )
        }
    }

    @Test
    fun supportedCodecTokensWorkWithoutMimeInformation() {
        mapOf(
            " FLAC " to "FLAC",
            " OPUS " to "Opus",
            " VORBIS " to "Vorbis",
            "alac" to "ALAC",
            "ac-3" to "AC-3",
            "ec-3" to "E-AC-3",
            "lpcm" to "PCM",
            "ogg" to "Ogg"
        ).forEach { (codecs, name) ->
            assertEquals(
                codecs,
                DecodedAudioSpecs(0, 0, 0, name),
                DecodedAudioSpecs.fromExoFormat(format(codecs = codecs))
            )
        }
    }

    @Test
    fun mimeParametersDoNotBecomePartOfTheFormatName() {
        assertEquals(
            "Opus",
            specs(format(mime = "audio/opus; codecs=opus")).formatName
        )
    }

    @Test
    fun averageBitrateTakesPriorityOverPeakAndHeaderAndTruncatesToKbps() {
        val result = specs(
            format(
                mime = "audio/mpeg",
                averageBitrate = 192_999,
                peakBitrate = 320_000
            ),
            headerBitrateKbps = 64
        )

        assertEquals(192, result.bitrateKbps)
        assertEquals("MP3 · 192 kbps", result.summaryLine())
    }

    @Test
    fun peakBitrateIsUsedWhenAverageIsUnknownOrZero() {
        listOf(-1, 0).forEach { average ->
            assertEquals(
                256,
                specs(
                    format(averageBitrate = average, peakBitrate = 256_000),
                    headerBitrateKbps = 64
                ).bitrateKbps
            )
        }
    }

    @Test
    fun positiveSubKilobitDecoderRatesAreClampedToOneKbps() {
        assertEquals(
            1,
            specs(format(averageBitrate = 999), headerBitrateKbps = 128).bitrateKbps
        )
        assertEquals(
            1,
            specs(format(peakBitrate = 1), headerBitrateKbps = 128).bitrateKbps
        )
    }

    @Test
    fun headerBitrateIsAlreadyInKbpsAndCanSupplyTheOnlyAvailableInformation() {
        val headerOnly = specs(null, headerBitrateKbps = 128)

        assertEquals(DecodedAudioSpecs(0, 0, 128, "Audio"), headerOnly)
        assertEquals("Audio · 128 kbps", headerOnly.summaryLine())
        assertEquals("Audio · 128 kbps", headerOnly.technicalDetail())
        assertEquals(
            DecodedAudioSpecs(0, 0, 64, "Opus"),
            DecodedAudioSpecs.fromExoFormat(format(mime = "audio/opus"), 64)
        )
        assertEquals(
            96,
            specs(
                format(averageBitrate = 0, peakBitrate = 0),
                headerBitrateKbps = 96
            ).bitrateKbps
        )
    }

    @Test
    fun absentInformationDoesNotCreateAudioSpecs() {
        assertNull(DecodedAudioSpecs.fromExoFormat(null))
        assertNull(DecodedAudioSpecs.fromExoFormat(null, 0))
        assertNull(DecodedAudioSpecs.fromExoFormat(null, -128))
        assertNull(DecodedAudioSpecs.fromExoFormat(format()))
        assertNull(DecodedAudioSpecs.fromExoFormat(format(codecs = "unknown")))
        assertNull(DecodedAudioSpecs.fromExoFormat(format(mime = "video/avc")))
    }

    @Test
    fun unknownAudioMimeRetainsItsSubtypeAndDisclosedMeasurements() {
        assertEquals(
            DecodedAudioSpecs(0, 0, 0, "UNKNOWN"),
            DecodedAudioSpecs.fromExoFormat(format(mime = "audio/unknown"))
        )
        assertEquals(
            DecodedAudioSpecs(2, 44_100, 0, "CUSTOM"),
            DecodedAudioSpecs.fromExoFormat(
                format(mime = "audio/x-custom", sampleRate = 44_100, channels = 2)
            )
        )
        assertEquals(
            DecodedAudioSpecs(1, 0, 0, "Audio"),
            DecodedAudioSpecs.fromExoFormat(format(channels = 1))
        )
    }

    @Test
    fun negativeMeasurementsAreClampedWithoutDiscardingKnownFormat() {
        assertEquals(
            DecodedAudioSpecs(0, 0, 0, "FLAC"),
            DecodedAudioSpecs.fromExoFormat(
                format(
                    mime = "audio/flac",
                    averageBitrate = -1,
                    peakBitrate = -1,
                    sampleRate = -1,
                    channels = -1
                ),
                headerBitrateKbps = -1
            )
        )
    }

    @Test
    fun summaryPrefersProfileThenBitrateThenSampleRate() {
        assertEquals(
            "HE-AAC · 64 kbps",
            DecodedAudioSpecs(2, 48_000, 64, "AAC", " HE-AAC ").summaryLine()
        )
        assertEquals(
            "AAC · 64 kbps",
            DecodedAudioSpecs(2, 48_000, 64, "AAC", "aac").summaryLine()
        )
        assertEquals(
            "AAC · 64 kbps",
            DecodedAudioSpecs(2, 48_000, 64, "AAC", " \t").summaryLine()
        )
        assertEquals(
            "FLAC · 96 kHz",
            DecodedAudioSpecs(2, 96_000, 0, "FLAC").summaryLine()
        )
        assertEquals("Opus", DecodedAudioSpecs(0, 0, 0, "Opus").summaryLine())
        assertEquals("Audio", DecodedAudioSpecs(0, 0, -1, " ").summaryLine())
    }

    @Test
    fun technicalDetailIncludesFormatProfileMeasurementsAndChannelLabel() {
        val base = DecodedAudioSpecs(1, 44_100, 128, "MP3")

        assertEquals("MP3 · 128 kbps · 44.1 kHz · Mono", base.technicalDetail())
        assertEquals(
            "MP3 · 128 kbps · 44.1 kHz · Stereo",
            base.copy(channels = 2).technicalDetail()
        )
        assertEquals(
            "MP3 · 128 kbps · 44.1 kHz · 5.1",
            base.copy(channels = 6).technicalDetail()
        )
        assertEquals(
            "MP3 · 128 kbps · 44.1 kHz · 8 ch",
            base.copy(channels = 8).technicalDetail()
        )
        assertEquals(
            "MP3 · 128 kbps · 44.1 kHz",
            base.copy(channels = 0).technicalDetail()
        )
        assertEquals(
            "MP3 · 128 kbps",
            base.copy(sampleRateHz = -1, channels = -1).technicalDetail()
        )
        assertEquals(
            "AAC (HE-AAC) · 64 kbps · 48 kHz · Stereo",
            DecodedAudioSpecs(2, 48_000, 64, "AAC", " HE-AAC ").technicalDetail()
        )
        assertEquals(
            "AAC",
            DecodedAudioSpecs(0, 0, 0, "AAC", "aac").technicalDetail()
        )
        assertEquals("Audio", DecodedAudioSpecs(0, 0, 0, "").technicalDetail())
    }

    @Test
    fun sampleRateFormattingPreservesPrecisionAndIsLocaleIndependent() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            mapOf(
                96_000 to "96",
                44_100 to "44.1",
                22_050 to "22.05",
                11_025 to "11.025",
                8_001 to "8.001"
            ).forEach { (rate, expected) ->
                val result = DecodedAudioSpecs(2, rate, 0, "FLAC")
                assertEquals("FLAC · $expected kHz", result.summaryLine())
                assertEquals("FLAC · $expected kHz · Stereo", result.technicalDetail())
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
