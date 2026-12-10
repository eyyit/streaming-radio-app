package com.impostorlabs.streamingradio.playback

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import java.math.BigDecimal
import java.util.Locale

data class DecodedAudioSpecs(
    val channels: Int,
    val sampleRateHz: Int,
    val bitrateKbps: Int,
    val formatName: String,
    val codecProfile: String? = null
) {
    fun summaryLine(): String = AudioSpecsDisplay(this).summary()

    fun compactSlashLine(): String = AudioSpecsDisplay(this).compactSlash()

    fun technicalDetail(): String = AudioSpecsDisplay(this).details()

    companion object {
        @androidx.annotation.OptIn(UnstableApi::class)
        fun fromExoFormat(
            format: Format?,
            headerBitrateKbps: Int? = null
        ): DecodedAudioSpecs? {
            val measurements = AudioMeasurements.read(format, headerBitrateKbps)
            val identity = AudioCodecHints(format?.sampleMimeType, format?.codecs).identify()
            if (identity == null && !measurements.hasInformation) return null

            return DecodedAudioSpecs(
                channels = measurements.channelCount,
                sampleRateHz = measurements.sampleRateHz,
                bitrateKbps = measurements.bitrateKbps,
                formatName = identity?.name ?: "Audio",
                codecProfile = identity?.profile
            )
        }
    }
}

/** Measurements use application units; zero represents an unavailable value. */
private data class AudioMeasurements(
    val channelCount: Int,
    val sampleRateHz: Int,
    val bitrateKbps: Int
) {
    val hasInformation: Boolean
        get() = channelCount > 0 || sampleRateHz > 0 || bitrateKbps > 0

    companion object {
        @androidx.annotation.OptIn(UnstableApi::class)
        fun read(format: Format?, advertisedBitrateKbps: Int?): AudioMeasurements {
            val decoderBitrateBps = when {
                format == null -> 0
                format.averageBitrate > 0 -> format.averageBitrate
                format.peakBitrate > 0 -> format.peakBitrate
                format.bitrate > 0 -> format.bitrate
                else -> 0
            }
            val selectedBitrateKbps = if (decoderBitrateBps > 0) {
                (decoderBitrateBps / 1_000).coerceAtLeast(1)
            } else {
                advertisedBitrateKbps?.coerceAtLeast(0) ?: 0
            }
            return AudioMeasurements(
                channelCount = format?.channelCount?.coerceAtLeast(0) ?: 0,
                sampleRateHz = format?.sampleRate?.coerceAtLeast(0) ?: 0,
                bitrateKbps = selectedBitrateKbps
            )
        }
    }
}

private data class AudioCodecIdentity(
    val name: String,
    val profile: String? = null
)

private class AudioCodecHints(mimeType: String?, codecList: String?) {
    private val mediaType = mimeType.orEmpty()
        .substringBefore(';')
        .trim()
        .lowercase(Locale.ROOT)

    private val identifiers = codecList.orEmpty()
        .lowercase(Locale.ROOT)
        .split(',')
        .map { it.trim() }
        .toSet()

    fun identify(): AudioCodecIdentity? {
        val family = AudioCodecFamily.entries.firstOrNull {
            it.recognizes(mediaType, identifiers)
        }
        if (family != null) {
            return AudioCodecIdentity(
                name = family.displayName,
                profile = if (family == AudioCodecFamily.AAC) aacProfile() else null
            )
        }

        if (!mediaType.startsWith("audio/")) return null
        val subtype = mediaType.removePrefix("audio/")
        if (subtype.isBlank()) return null
        return AudioCodecIdentity(subtype.removePrefix("x-").uppercase(Locale.ROOT))
    }

    private fun aacProfile(): String? = when {
        "mp4a.40.29" in identifiers -> "HE-AAC v2"
        "mp4a.40.5" in identifiers -> "HE-AAC"
        "mp4a.40.2" in identifiers -> "AAC-LC"
        "aacp" in mediaType -> "HE-AAC"
        else -> null
    }
}

/** Declaration order resolves overlapping MIME and codec hints. */
private enum class AudioCodecFamily(val displayName: String) {
    E_AC3("E-AC-3"),
    AC3("AC-3"),
    ALAC("ALAC"),
    FLAC("FLAC"),
    OPUS("Opus"),
    VORBIS("Vorbis"),
    MP3("MP3"),
    AAC("AAC"),
    WAV("WAV"),
    PCM("PCM"),
    OGG("Ogg");

    fun recognizes(mediaType: String, identifiers: Set<String>): Boolean = when (this) {
        E_AC3 ->
            "eac3" in mediaType || "e-ac-3" in mediaType ||
                "ec-3" in identifiers || "eac3" in identifiers

        AC3 ->
            "ac3" in mediaType || "ac-3" in mediaType ||
                "ac-3" in identifiers || "ac3" in identifiers

        ALAC -> "alac" in mediaType || "alac" in identifiers
        FLAC -> "flac" in mediaType || "flac" in identifiers
        OPUS -> "opus" in mediaType || "opus" in identifiers
        VORBIS -> "vorbis" in mediaType || "vorbis" in identifiers

        MP3 ->
            mediaType == "audio/mpeg" || mediaType == "audio/mp3" ||
                "mp3" in identifiers || "mp4a.40.34" in identifiers ||
                "mp4a.6b" in identifiers

        AAC ->
            mediaType.startsWith("audio/mp4a") || "aac" in mediaType ||
                identifiers.any { it.startsWith("mp4a") || "aac" in it }

        WAV -> "wav" in mediaType

        PCM ->
            mediaType == "audio/raw" || "pcm" in mediaType ||
                identifiers.any { it.startsWith("pcm") || it == "lpcm" }

        OGG -> "ogg" in mediaType || "ogg" in identifiers
    }
}

private class AudioSpecsDisplay(private val specs: DecodedAudioSpecs) {
    private val profile = specs.codecProfile?.trim()?.takeIf { it.isNotEmpty() }
    private val baseName = specs.formatName.ifBlank { "Audio" }

    fun summary(): String {
        val heading = if (profile != null && !profile.equals(specs.formatName, true)) {
            profile
        } else {
            baseName
        }
        val measurement = bitrateText() ?: sampleRateText()
        return if (measurement == null) heading else "$heading · $measurement"
    }

    fun compactSlash(): String {
        val heading = if (profile != null && !profile.equals(specs.formatName, true)) {
            profile
        } else {
            baseName
        }
        val measurement = bitrateText() ?: sampleRateText()
        return if (measurement == null) heading else "$heading/$measurement"
    }

    fun details(): String = buildString {
        append(baseName)
        if (profile != null && !profile.equals(baseName, true)) {
            append(" (")
            append(profile)
            append(')')
        }
        for (component in arrayOf(bitrateText(), sampleRateText(), channelText())) {
            if (component != null) {
                append(" · ")
                append(component)
            }
        }
    }

    private fun bitrateText(): String? =
        if (specs.bitrateKbps > 0) "${specs.bitrateKbps} kbps" else null

    private fun sampleRateText(): String? {
        if (specs.sampleRateHz <= 0) return null
        val kilohertz = BigDecimal.valueOf(specs.sampleRateHz.toLong(), 3)
            .stripTrailingZeros()
            .toPlainString()
        return "$kilohertz kHz"
    }

    private fun channelText(): String? = when {
        specs.channels <= 0 -> null
        specs.channels == 1 -> "Mono"
        specs.channels == 2 -> "Stereo"
        specs.channels == 6 -> "5.1"
        else -> "${specs.channels} ch"
    }
}
