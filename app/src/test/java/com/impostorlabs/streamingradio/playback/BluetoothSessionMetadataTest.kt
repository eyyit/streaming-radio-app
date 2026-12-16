package com.impostorlabs.streamingradio.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.MediaSession
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistLibrary
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.QueuePlayMode
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class BluetoothSessionMetadataTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private val localAppController
        get() = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            context.packageName,
            android.os.Process.myPid(),
            android.os.Process.myUid(),
            0,
            0,
            false,
            Bundle.EMPTY,
            true
        )

    @Before
    fun setUp() {
        shadowOf(context as android.app.Application).declareComponentUnbindable(
            ComponentName(context, StreamingRadioService::class.java)
        )
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("station_navigation", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val sourceUrl = PlaylistLibrary.LOCAL_SNAPSHOT_URL
        val sources = JSONArray().put(
            JSONObject()
                .put("id", "bt")
                .put("url", sourceUrl)
                .put("name", "BT Test")
        )
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", sources.toString()).commit()

        val file = File(
            context.filesDir,
            "playlists/${PlaylistM3uCodec.stableKey(sourceUrl)}.m3u"
        )
        file.parentFile!!.mkdirs()
        file.writeText(
            "#EXTM3U\n" +
                "#EXTINF:-1,Harbor Radio\nhttps://radio.example/a\n" +
                "#EXTINF:-1,Night FM\nhttps://radio.example/b\n"
        )

        AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
            presetOrder = emptyList()
            playMode = QueuePlayMode.SAVED_ORDER
        }
    }

    @After
    fun tearDown() {
        StationCatalog.resetForTest()
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    private fun readField(target: Any, name: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        return null
    }

    private data class CompatSnapshot(
        val metaTitle: String?,
        val metaArtist: String?,
        val metaAlbum: String?,
        val metaMediaId: String?,
        val queueTitle: String?,
        val queueSubtitle: String?,
        val queueDescription: String?,
        val queueMediaId: String?
    )

    private fun readCompatSnapshot(session: MediaSession): CompatSnapshot {
        val impl = readField(session, "impl")!!
        val legacyStub = readField(impl, "sessionLegacyStub")!!
        val sessionCompat = readField(legacyStub, "sessionCompat")!!
        val compatImpl = readField(sessionCompat, "impl")!!

        val playbackState = readField(compatImpl, "playbackState")
        val activeQueueId = playbackState?.javaClass?.getMethod("getActiveQueueItemId")
            ?.invoke(playbackState) as? Long
        val queue = readField(compatImpl, "queue") as? List<*>
        val activeQueueItem = queue?.firstOrNull { item ->
            val qid = item?.javaClass?.getMethod("getQueueId")?.invoke(item) as? Long
            qid == activeQueueId
        }
        val desc = activeQueueItem?.javaClass?.getMethod("getDescription")?.invoke(activeQueueItem)

        val meta = readField(compatImpl, "metadata")
        val bundle = meta?.javaClass?.getMethod("getBundle")?.invoke(meta) as? Bundle

        return CompatSnapshot(
            metaTitle = bundle?.getString("android.media.metadata.TITLE"),
            metaArtist = bundle?.getString("android.media.metadata.ARTIST"),
            metaAlbum = bundle?.getString("android.media.metadata.ALBUM"),
            metaMediaId = bundle?.getString("android.media.metadata.MEDIA_ID"),
            queueTitle = desc?.javaClass?.getMethod("getTitle")?.invoke(desc)?.toString(),
            queueSubtitle = desc?.javaClass?.getMethod("getSubtitle")?.invoke(desc)?.toString(),
            queueDescription = desc?.javaClass?.getMethod("getDescription")?.invoke(desc)?.toString(),
            queueMediaId = desc?.javaClass?.getMethod("getMediaId")?.invoke(desc)?.toString()
        )
    }

    @Test
    fun phoneLegacySessionKeepsQueueAndMetadataInSyncAcrossIcyTrackChanges() {
        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val service = controller.get()
            val session = service.onGetSession(localAppController)!!
            shadowOf(Looper.getMainLooper()).idle()

            val station = StationCatalog.get(context).all().first()

            val initial = readCompatSnapshot(session)
            assertEquals("Harbor Radio", initial.metaTitle)
            assertEquals("Harbor Radio", initial.metaArtist)
            if (!BuildConfig.IS_AUTOMOTIVE) {
                assertEquals("Harbor Radio", initial.metaAlbum)
                assertEquals(initial.metaTitle, initial.queueTitle)
                assertEquals(initial.metaArtist, initial.queueSubtitle)
                assertEquals(initial.metaAlbum, initial.queueDescription)
                assertEquals(initial.metaMediaId, initial.queueMediaId)
            }

            val raw1 = "StreamTitle='Pink Floyd - Time';".toByteArray(Charsets.UTF_8)
            service.metadataCoordinatorForTest().accept(Metadata(IcyInfo(raw1, "Pink Floyd - Time", null)))
            shadowOf(Looper.getMainLooper()).idle()

            val track1 = readCompatSnapshot(session)
            assertEquals("Time", track1.metaTitle)
            assertEquals("Pink Floyd", track1.metaArtist)
            assertEquals(station.channelId, RadioStation.parseChannelId(track1.metaMediaId))
            if (!BuildConfig.IS_AUTOMOTIVE) {
                assertEquals("Harbor Radio", track1.metaAlbum)
                assertEquals(track1.metaTitle, track1.queueTitle)
                assertEquals(track1.metaArtist, track1.queueSubtitle)
                assertEquals(track1.metaAlbum, track1.queueDescription)
                assertEquals(track1.metaMediaId, track1.queueMediaId)
                assertNotEquals(initial.metaMediaId, track1.metaMediaId)
            }

            val raw2 = "StreamTitle='Daft Punk - Digital Love';".toByteArray(Charsets.UTF_8)
            service.metadataCoordinatorForTest().accept(Metadata(IcyInfo(raw2, "Daft Punk - Digital Love", null)))
            shadowOf(Looper.getMainLooper()).idle()

            val track2 = readCompatSnapshot(session)
            assertEquals("Digital Love", track2.metaTitle)
            assertEquals("Daft Punk", track2.metaArtist)
            assertEquals(station.channelId, RadioStation.parseChannelId(track2.metaMediaId))
            if (!BuildConfig.IS_AUTOMOTIVE) {
                assertEquals("Harbor Radio", track2.metaAlbum)
                assertEquals(track2.metaTitle, track2.queueTitle)
                assertEquals(track2.metaArtist, track2.queueSubtitle)
                assertEquals(track2.metaAlbum, track2.queueDescription)
                assertEquals(track2.metaMediaId, track2.queueMediaId)
                assertNotNull(track2.metaMediaId)
                assertNotEquals(track1.metaMediaId, track2.metaMediaId)
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun trustedBluetoothLegacyControllersAreAcceptedAndSpoofedControllersRejected() {
        val packageManager = shadowOf(context.packageManager)
        fun installCallerPackage(name: String, uid: Int) {
            packageManager.installPackage(android.content.pm.PackageInfo().apply {
                packageName = name
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = name
                    this.uid = uid
                }
            })
        }
        installCallerPackage("com.android.bluetooth", 1002)
        installCallerPackage("com.evil.spoof", 22001)

        val controller = Robolectric.buildService(StreamingRadioService::class.java)
        try {
            controller.create()
            val service = controller.get()
            val session = service.onGetSession(localAppController)!!
            val callback = service.createTestLibraryCallback()

            fun legacyController(pkg: String, uid: Int) =
                MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    pkg,
                    1234,
                    uid,
                    MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                    0,
                    false,
                    Bundle.EMPTY,
                    true
                )

            val aospBt = callback.onConnect(session, legacyController("com.android.bluetooth", 1002))
            assertTrue(aospBt.isAccepted)
            assertTrue(aospBt.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
            assertTrue(aospBt.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))

            val googleBt = callback.onConnect(session, legacyController("com.google.android.bluetooth", 1002))
            assertTrue(googleBt.isAccepted)
            assertTrue(googleBt.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
            assertTrue(googleBt.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))

            for (untrusted in listOf(
                legacyController("com.android.bluetooth", 22001),
                legacyController("com.evil.spoof", 1002)
            )) {
                val result = callback.onConnect(session, untrusted)
                assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
                if (!BuildConfig.IS_AUTOMOTIVE) {
                    assertFalse(result.isAccepted)
                }
            }
        } finally {
            controller.destroy()
        }
    }
}
