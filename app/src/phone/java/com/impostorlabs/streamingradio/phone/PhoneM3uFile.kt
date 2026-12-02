package com.impostorlabs.streamingradio.phone

import com.impostorlabs.streamingradio.data.CatalogLimits
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.RadioStation
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Reads local playlist bytes within policy and rejects invalid UTF-8. */
internal object PhoneM3uFile {
    fun read(input: InputStream): ByteArray = readPlaylistBytes(input)

    fun parse(bytes: ByteArray): Parsed = decodePlaylistBytes(bytes)

    private fun playlistSizeLimitBytes(): Int = CatalogLimits.MAX_BYTES

    private fun enforcePlaylistSize(byteCount: Long) {
        require(byteCount <= playlistSizeLimitBytes()) {
            "M3U file exceeds 1 MiB. Choose a smaller file."
        }
    }

    private fun readPlaylistBytes(input: InputStream): ByteArray {
        val playlistBytes = ByteArrayOutputStream()
        val transferChunk = ByteArray(8_192)
        input.use { playlistStream ->
            var bytesRead = playlistStream.read(transferChunk)
            while (bytesRead >= 0) {
                enforcePlaylistSize(playlistBytes.size().toLong() + bytesRead)
                playlistBytes.write(transferChunk, 0, bytesRead)
                bytesRead = playlistStream.read(transferChunk)
            }
        }
        return playlistBytes.toByteArray()
    }

    private fun decodePlaylistBytes(bytes: ByteArray): Parsed {
        enforcePlaylistSize(bytes.size.toLong())
        val playlistDecoder = StandardCharsets.UTF_8.newDecoder().apply {
            onMalformedInput(CodingErrorAction.REPORT)
            onUnmappableCharacter(CodingErrorAction.REPORT)
        }
        val playlistText = try {
            playlistDecoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("M3U file must use valid UTF-8.")
        }
        return Parsed(
            body = playlistText,
            stations = PlaylistLibrary.parseCachedPlaylist(
                playlistText,
                PlaylistLibrary.LOCAL_SNAPSHOT_URL
            )
        )
    }

    data class Parsed(val body: String, val stations: List<RadioStation>)
}
