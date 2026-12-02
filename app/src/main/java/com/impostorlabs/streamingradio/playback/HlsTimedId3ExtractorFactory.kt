package com.impostorlabs.streamingradio.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException

/** Adds a timed metadata track when packed MP3 extraction needs one. */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal class HlsTimedId3ExtractorFactory(
    delegate: HlsExtractorFactory = DefaultHlsExtractorFactory(),
) : HlsExtractorFactory by delegate {
    private val extractorSelector = delegate

    override fun setSubtitleParserFactory(
        subtitleParserFactory: SubtitleParser.Factory,
    ) = apply {
        extractorSelector.setSubtitleParserFactory(subtitleParserFactory)
    }

    override fun experimentalParseSubtitlesDuringExtraction(
        parseSubtitlesDuringExtraction: Boolean,
    ) = apply {
        extractorSelector.experimentalParseSubtitlesDuringExtraction(
            parseSubtitlesDuringExtraction,
        )
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(
        codecsToParseWithinGopSampleDependencies: Int,
    ) = apply {
        extractorSelector.experimentalSetCodecsToParseWithinGopSampleDependencies(
            codecsToParseWithinGopSampleDependencies,
        )
    }

    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId,
    ): HlsMediaChunkExtractor {
        // Selection may consume the opening tag; snapshot it before sniffing.
        val leadingTag = LeadingTagReader.capture(sniffingExtractorInput)
        val chunkExtractor = extractorSelector.createExtractor(
            uri,
            format,
            muxedCaptionFormats,
            timestampAdjuster,
            responseHeaders,
            sniffingExtractorInput,
            playerId,
        )

        return when {
            !chunkExtractor.isPackedAudioExtractor -> chunkExtractor
            !isMp3Segment(sniffingExtractorInput) -> chunkExtractor
            else -> PackedMp3Id3Extractor(
                delegate = chunkExtractor,
                initialSnapshot = leadingTag,
                captureAtRead = false,
            )
        }
    }

    private fun isMp3Segment(input: ExtractorInput): Boolean {
        return try {
            Mp3Extractor().sniff(input)
        } catch (_: EOFException) {
            false
        } finally {
            input.resetPeekPosition()
        }
    }
}

/** Publishes the opening tag using the timestamp supplied by audio extraction. */
@OptIn(UnstableApi::class)
internal class PackedMp3Id3Extractor(
    delegate: HlsMediaChunkExtractor,
    initialSnapshot: ByteArray? = null,
    captureAtRead: Boolean = true,
) : HlsMediaChunkExtractor by delegate {
    private val segmentExtractor = delegate
    private var captureOnNextRead = captureAtRead
    private var queuedTag = initialSnapshot
    private var metadataSink: TrackOutput? = null

    override fun init(extractorOutput: ExtractorOutput) {
        segmentExtractor.init(MetadataTrackOutput(extractorOutput))
    }

    override fun read(extractorInput: ExtractorInput): Boolean {
        prepareLeadingTag(extractorInput)
        return segmentExtractor.read(extractorInput)
    }

    override fun recreate(): HlsMediaChunkExtractor {
        return PackedMp3Id3Extractor(segmentExtractor.recreate())
    }

    override fun onTruncatedSegmentParsed() {
        queuedTag = null
        segmentExtractor.onTruncatedSegmentParsed()
    }

    private fun prepareLeadingTag(input: ExtractorInput) {
        if (captureOnNextRead) {
            queuedTag = LeadingTagReader.capture(input)
            // Keep capture enabled if a retryable input failure escapes.
            captureOnNextRead = false
        }
    }

    private fun publishLeadingTag(audioTimeUs: Long) {
        val tagBytes = queuedTag ?: return
        val trackSink = metadataSink ?: return

        trackSink.sampleData(ParsableByteArray(tagBytes), tagBytes.size)
        trackSink.sampleMetadata(
            audioTimeUs,
            C.BUFFER_FLAG_KEY_FRAME,
            tagBytes.size,
            0,
            null,
        )
        queuedTag = null
    }

    private inner class MetadataTrackOutput(
        private val chunkOutput: ExtractorOutput,
    ) : ExtractorOutput by chunkOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            val trackSink = chunkOutput.track(id, type)
            if (type != C.TRACK_TYPE_AUDIO) return trackSink
            return AudioTimestampOutput(trackSink)
        }

        override fun endTracks() {
            val tagSink = chunkOutput.track(1, C.TRACK_TYPE_METADATA)
            tagSink.format(
                Format.Builder()
                    .setSampleMimeType(MimeTypes.APPLICATION_ID3)
                    .build(),
            )
            metadataSink = tagSink
            chunkOutput.endTracks()
        }
    }

    private inner class AudioTimestampOutput(
        private val audioSink: TrackOutput,
    ) : TrackOutput by audioSink {
        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            // Audio already carries the segment's transport timestamp adjustment.
            publishLeadingTag(timeUs)
            audioSink.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }
    }
}

@OptIn(UnstableApi::class)
private object LeadingTagReader {
    private const val HEADER_BYTES = 10
    private const val MAX_TAG_BYTES = 16 * 1024

    fun capture(input: ExtractorInput): ByteArray? {
        return try {
            val prefix = ByteArray(HEADER_BYTES)
            if (!input.peekFully(prefix, 0, prefix.size, true)) return null

            val tagLength = boundedTagLength(prefix) ?: return null
            val tagBytes = prefix.copyOf(tagLength)
            input.peekFully(tagBytes, HEADER_BYTES, tagLength - HEADER_BYTES)
            tagBytes
        } catch (_: EOFException) {
            null
        } finally {
            input.resetPeekPosition()
        }
    }

    private fun boundedTagLength(prefix: ByteArray): Int? {
        val signatureMatches =
            prefix[0] == 'I'.code.toByte() &&
                prefix[1] == 'D'.code.toByte() &&
                prefix[2] == '3'.code.toByte()
        if (!signatureMatches || prefix[3].toInt() !in 2..4) return null

        var declaredLength = 0
        for (index in 6 until HEADER_BYTES) {
            val sizeByte = prefix[index].toInt()
            if ((sizeByte and 0x80) != 0) return null
            declaredLength = (declaredLength shl 7) or sizeByte
        }

        // A v2.4 footer is included in the declared length.
        val tagLength = HEADER_BYTES + declaredLength
        if (tagLength > MAX_TAG_BYTES) return null
        return tagLength
    }
}
