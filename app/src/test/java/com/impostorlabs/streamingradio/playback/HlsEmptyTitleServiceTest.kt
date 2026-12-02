package com.impostorlabs.streamingradio.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.extractor.metadata.id3.Id3Decoder
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.StationCatalog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class HlsEmptyTitleServiceTest {
    @Test
    fun emptyHlsSnapshotClearsTitleAndCoverAndSameTitleCanReturn() =
        withService { _, events ->
            events.onMetadata(id3("Artist - Song"))
            assertEquals(
                "Artist - Song",
                LivePlaybackHub.snapshot().announcement!!.rawText
            )

            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))
            assertEquals(COVER_URI, LivePlaybackHub.snapshot().artworkUri)

            events.onMetadata(id3(""))
            assertNull(
                "An explicit empty HLS title must clear the published track",
                LivePlaybackHub.snapshot().announcement
            )
            assertNull(LivePlaybackHub.snapshot().artworkUri)

            events.onMetadata(id3(""))
            assertNull(LivePlaybackHub.snapshot().announcement)
            assertNull(LivePlaybackHub.snapshot().artworkUri)

            events.onMetadata(id3("Artist - Song"))
            assertEquals(
                "Artist - Song",
                LivePlaybackHub.snapshot().announcement!!.rawText
            )

            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))
            events.onMetadata(id3(""))
            assertNull(LivePlaybackHub.snapshot().announcement)
            assertNull(LivePlaybackHub.snapshot().artworkUri)
        }

    @Test
    fun blankIcyTitleClearsTitleAndCoverAndSameTitleCanReturn() =
        withService { _, events ->
            events.onMetadata(id3("Artist - Song"))
            assertNotNull(LivePlaybackHub.snapshot().announcement)
            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))

            val raw = "StreamTitle='';".toByteArray(Charsets.UTF_8)
            val emptyTitle = Metadata(IcyInfo(raw, "", null))
            events.onMetadata(emptyTitle)

            assertNull(
                "An explicit empty ICY title must clear the published track",
                LivePlaybackHub.snapshot().announcement
            )
            assertNull(LivePlaybackHub.snapshot().artworkUri)

            // A repeated explicit clear must also remove any subsequently published cover.
            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))
            events.onMetadata(emptyTitle)
            assertNull(LivePlaybackHub.snapshot().announcement)
            assertNull(LivePlaybackHub.snapshot().artworkUri)

            val restored = "StreamTitle='Artist - Song';".toByteArray(Charsets.UTF_8)
            events.onMetadata(Metadata(IcyInfo(restored, "Artist - Song", null)))
            assertEquals(
                "Artist - Song",
                LivePlaybackHub.snapshot().announcement!!.rawText
            )
        }

    @Test
    fun blankIcyTitleWithExplicitArtworkClearClearsTitleAndCover() =
        withService { _, events ->
            val initialRaw =
                "StreamTitle='Artist - Song';StreamArtwork='https://radio.example/cover.jpg';"
                    .toByteArray(Charsets.UTF_8)
            events.onMetadata(Metadata(IcyInfo(initialRaw, "Artist - Song", null)))
            val announcement = LivePlaybackHub.snapshot().announcement
            assertNotNull(announcement)
            assertEquals("Artist - Song", announcement!!.rawText)
            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))

            val raw = "StreamTitle='';StreamArtwork='';".toByteArray(Charsets.UTF_8)
            events.onMetadata(Metadata(IcyInfo(raw, "", null)))

            assertNull(LivePlaybackHub.snapshot().announcement)
            assertNull(LivePlaybackHub.snapshot().artworkUri)
        }

    @Test
    fun absentMalformedAndDuplicateIcyTitleFieldsPreserveTitleAndCover() =
        withService { _, events ->
            events.onMetadata(id3("Artist - Song"))
            val announcement = LivePlaybackHub.snapshot().announcement
            assertNotNull(announcement)
            LivePlaybackHub.dispatch(PlaybackSignal.ArtworkUpdated(COVER_URI))

            listOf(
                "",
                "StreamUrl='https://radio.example/live';",
                "StreamTitle=broken;",
                "StreamTitle='unterminated",
                "StreamTitle='';StreamTitle='';",
                "StreamTitle='';StreamTitle=broken;"
            ).forEach { text ->
                events.onMetadata(
                    Metadata(IcyInfo(text.toByteArray(Charsets.UTF_8), null, null))
                )

                assertEquals(text, announcement, LivePlaybackHub.snapshot().announcement)
                assertEquals(text, COVER_URI, LivePlaybackHub.snapshot().artworkUri)
            }
        }

    private fun withService(
        block: (StreamingRadioService, Player.Listener) -> Unit
    ) {
        val context = RuntimeEnvironment.getApplication()
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val settings = AppPreferences(context).apply {
            onlineArtworkEnabled = false
        }
        val catalog = StationCatalog.get(context)
        val source = catalog.saveLocalPlaylist(
            "HLS fixture",
            "#EXTM3U\n#EXTINF:-1,HLS fixture\nhttps://radio.example/live.m3u8\n"
        )
        val station = catalog.sourceStations(source.id).single()
        settings.activeBrowseParent = "/playlist/${source.id}"

        // Bind a real loaded station without creating a session or preparing the stream.
        val service = Robolectric.buildService(StreamingRadioService::class.java).get()
        val player = ExoPlayer.Builder(context).build()
        player.setMediaItem(
            MediaItem.Builder()
                .setMediaId(station.sessionItemId)
                .setUri(station.streamUri)
                .build()
        )
        service.bindForTest(
            settings,
            catalog,
            player,
            SessionMetadataComposer(context, settings)
        )
        val events = service.createTestPlayerListener()
        try {
            assertEquals(station.channelId, LivePlaybackHub.snapshot().activeChannelId)
            block(service, events)
        } finally {
            try {
                service.onDestroy()
            } finally {
                StationCatalog.resetForTest()
                LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
            }
        }
    }

    private fun id3(title: String): Metadata {
        fun sync(size: Int) = byteArrayOf(
            (size shr 21 and 127).toByte(),
            (size shr 14 and 127).toByte(),
            (size shr 7 and 127).toByte(),
            (size and 127).toByte()
        )

        fun frame(id: String, text: String): ByteArray {
            val payload = byteArrayOf(3) + text.toByteArray(Charsets.UTF_8)
            return id.toByteArray(Charsets.US_ASCII) +
                sync(payload.size) +
                byteArrayOf(0, 0) +
                payload
        }

        val body = frame("TIT2", title) + frame("TXXX", "StreamArtwork\u0000")
        val bytes = "ID3".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(4, 0, 0) +
            sync(body.size) +
            body
        return Id3Decoder().decode(bytes, bytes.size)!!
    }

    private companion object {
        const val COVER_URI = "content://fixture/cover"
    }
}
