package com.impostorlabs.streamingradio.phone

import java.net.URI
import java.util.Locale

/** Cast compatibility rules that can also run in plain JVM tests. */
internal object PhoneCastPolicy {
    fun contentType(
        uri: String,
        variantLabel: String = "",
        measuredCodec: String? = null,
        sampleMimeType: String? = null,
        containerMimeType: String? = null
    ): String? {
        val streamPath = runCatching { URI(uri).path.orEmpty() }.getOrDefault("")
            .lowercase(Locale.ROOT)
            .trimEnd('/')
        val variantHint = variantLabel.lowercase(Locale.ROOT)
        val detectedEncoding = measuredCodec.orEmpty().uppercase(Locale.ROOT)
        val sampleUsesAac = when (sampleMimeType) {
            "audio/aac", "audio/aacp" -> true
            else -> sampleMimeType?.startsWith("audio/mp4a") == true
        }
        return when {
            containerMimeType in setOf(
                "application/x-mpegURL",
                "application/vnd.apple.mpegurl",
                "audio/mpegurl",
                "audio/x-mpegurl"
            ) || streamPath.endsWith(".m3u8") || Regex("\\bhls\\b").containsMatchIn(variantHint) ->
                "application/vnd.apple.mpegurl"
            containerMimeType in setOf("audio/mp4", "video/mp4", "application/mp4") ||
                streamPath.endsWith(".m4a") || streamPath.endsWith(".mp4") ->
                if (sampleMimeType == null ||
                    sampleUsesAac
                ) "audio/mp4" else null
            containerMimeType in setOf("audio/ogg", "application/ogg") ||
                streamPath.endsWith(".ogg") || streamPath.endsWith(".oga") || streamPath.endsWith(".opus") ||
                hasTerminalPathToken(streamPath, "ogg") || hasTerminalPathToken(streamPath, "opus") ->
                when (sampleMimeType) {
                    null, "audio/opus" -> "audio/ogg"
                    "audio/vorbis" -> "audio/ogg; codecs=vorbis"
                    "audio/flac" -> "audio/ogg; codecs=flac"
                    else -> null
                }
            hasTerminalPathToken(streamPath, "flacm") ->
                if (containerMimeType in setOf(null, "audio/ogg", "application/ogg") &&
                    (sampleMimeType == null || sampleMimeType == "audio/flac")
                ) "audio/ogg; codecs=flac" else null
            containerMimeType in setOf(
                "audio/webm",
                "video/webm",
                "audio/x-matroska",
                "video/x-matroska"
            ) || streamPath.endsWith(".webm") ->
                if (sampleMimeType == null || sampleMimeType in setOf("audio/opus", "audio/vorbis")) "audio/webm"
                else null
            containerMimeType in setOf("audio/wav", "audio/x-wav", "audio/vnd.wave") ||
                streamPath.endsWith(".wav") ->
                if (sampleMimeType == null ||
                    sampleMimeType in setOf("audio/raw", "audio/wav", "audio/x-wav")
                ) "audio/wav" else null
            sampleUsesAac -> "audio/aac"
            sampleMimeType in setOf("audio/mpeg", "audio/mpeg-L1", "audio/mpeg-L2", "audio/mp3") -> "audio/mpeg"
            sampleMimeType == "audio/opus" && containerMimeType == null -> "audio/ogg"
            sampleMimeType == "audio/vorbis" && containerMimeType == null -> "audio/ogg; codecs=vorbis"
            sampleMimeType == "audio/flac" && containerMimeType != null &&
                containerMimeType !in setOf("audio/flac", "application/flac", "application/x-flac") -> null
            sampleMimeType == "audio/flac" || hasTerminalPathToken(streamPath, "flac") ||
                Regex("\\bflac\\b").containsMatchIn(variantHint) || detectedEncoding == "FLAC" -> "audio/flac"
            hasTerminalPathToken(streamPath, "aacp") || "aacp" in variantHint || detectedEncoding.startsWith("AAC+") ->
                "audio/aac"
            hasTerminalPathToken(streamPath, "aac") || Regex("\\baac\\b").containsMatchIn(variantHint) ||
                detectedEncoding.startsWith("AAC") -> "audio/aac"
            hasTerminalPathToken(streamPath, "mp3") || Regex("\\bmp3\\b").containsMatchIn(variantHint) ||
                detectedEncoding == "MP3" -> "audio/mpeg"
            else -> null
        }
    }

    private fun hasTerminalPathToken(path: String, token: String): Boolean {
        val escapedToken = Regex.escape(token)
        return Regex("(?:^|[._/-])(?:$escapedToken(?:[._-]?\\d+k?)?|\\d+k?[._-]?$escapedToken)$").containsMatchIn(path)
    }

    fun shouldPauseLocalAfterLoad(
        loadSucceeded: Boolean,
        localUri: String?,
        requestedUri: String
    ): Boolean = loadSucceeded && localUri == requestedUri

    fun shouldLoadCurrentStream(
        userSelectedReceiver: Boolean,
        ownsRemoteMedia: Boolean,
        remoteUri: String?,
        requestedUri: String?,
        remoteStationId: String? = null,
        requestedStationId: String? = null
    ): Boolean = requestedUri != null &&
        (userSelectedReceiver || ownsRemoteMedia &&
            (remoteUri != requestedUri || remoteStationId != requestedStationId))

    fun ownsRemoteMedia(owner: String?): Boolean = owner == OWNER_MARKER

    const val OWNER_MARKER = "streaming-radio-phone"
}
