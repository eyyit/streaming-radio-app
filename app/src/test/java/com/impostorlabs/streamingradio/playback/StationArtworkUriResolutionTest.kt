package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.CatalogSourceKind
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StationArtworkUriResolutionTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: ArtworkContentProvider

    @Before
    fun setUp() {
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("station_artwork_checks", Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppPreferences(context).onlineArtworkEnabled = true

        // Resolution fixtures use the provider's same-UID access path.
        ShadowBinder.setCallingUid(context.applicationInfo.uid)
        val appContext = this.context
        provider = ArtworkContentProvider().apply {
            attachInfo(
                appContext,
                ProviderInfo().apply {
                    authority = ArtworkContentProvider.providerAuthority(appContext)
                }
            )
        }
    }

    @After
    fun tearDown() {
        ShadowBinder.reset()
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("station_artwork_checks", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun rejectedStoreImageKeepsStationAddressAndFailsProviderResolution() {
        val station = station()
        val file = writeStationImage(station, 563, 450)

        try {
            assertFalse(StationArtworkStore.hasDownloaded(context, station))
            val actual = SessionMetadataComposer(context, AppPreferences(context))
                .stationArtworkUri(station)

            assertEquals(stationUri(station), actual)
            assertNull(actual.query)
            assertProviderImageUnavailable(actual)
        } finally {
            file.delete()
        }
    }

    @Test
    fun disabledOnlineArtworkKeepsStationAddressButDoesNotServeDownloadedImage() {
        val station = station()
        val file = writeStationImage(station, 563, 512)
        val prefs = AppPreferences(context)
        val composer = SessionMetadataComposer(context, prefs)

        try {
            assertTrue(StationArtworkStore.hasDownloaded(context, station))
            val actual = composer.stationArtworkUri(station)
            assertEquals(stationUri(station), actual)
            assertProviderImageEquals(file, actual)

            prefs.onlineArtworkEnabled = false

            assertFalse(StationArtworkStore.hasDownloaded(context, station))
            assertEquals(actual, composer.stationArtworkUri(station))
            assertProviderImageUnavailable(actual)
            assertTrue("downloaded bytes remain available for later use", file.isFile)
        } finally {
            prefs.onlineArtworkEnabled = true
            file.delete()
        }
    }

    @Test
    fun suppliedNonNetworkArtworkLinksNeverBecomeProviderAddresses() {
        val station = station()
        val composer = SessionMetadataComposer(context, AppPreferences(context))

        listOf(
            "file:///data/user/0/app/private.png",
            "content://provider/private-image"
        ).forEach { artworkLink ->
            val actual = composer.stationArtworkUri(station.copy(artworkLink = artworkLink))

            assertEquals(artworkLink, stationUri(station), actual)
            assertNull(actual.query)
            assertProviderImageUnavailable(actual)
        }
    }

    @Test
    fun explicitGenericChoiceKeepsStationAddressButDoesNotServeDownloadedImage() {
        val station = station()
        val file = writeStationImage(station, 563, 512)
        val composer = SessionMetadataComposer(context, AppPreferences(context))

        try {
            assertTrue(StationArtworkStore.hasDownloaded(context, station))
            val actual = composer.stationArtworkUri(station)
            assertEquals(stationUri(station), actual)
            assertProviderImageEquals(file, actual)

            runBlocking {
                assertTrue(StationArtworkStore.useGeneric(context, station))
            }

            assertTrue(StationArtworkStore.isGeneric(context, station))
            assertFalse(StationArtworkStore.hasDownloaded(context, station))
            assertEquals(actual, composer.stationArtworkUri(station))
            assertProviderImageUnavailable(actual)
            assertTrue("generic selection retains downloaded bytes", file.isFile)
        } finally {
            file.delete()
        }
    }

    @Test
    fun acceptedStoreImageResolvesThroughUnversionedStationAddress() {
        val station = station()
        val composer = SessionMetadataComposer(context, AppPreferences(context))
        val actual = composer.stationArtworkUri(station)

        assertEquals(stationUri(station), actual)
        assertNull(actual.query)
        assertProviderImageUnavailable(actual)

        val file = writeStationImage(station, 563, 512)
        try {
            assertTrue(StationArtworkStore.hasDownloaded(context, station))
            assertEquals(actual, composer.stationArtworkUri(station))
            assertProviderImageEquals(file, actual)
        } finally {
            file.delete()
        }
    }

    @Test
    fun customLocalArtworkResolvesThroughUnversionedCustomAddress() {
        val station = station()
        val downloaded = writeStationImage(station, 563, 512)
        val key = PlaylistM3uCodec.stableKey(station.channelId)
        val directory = File(context.filesDir, "custom-art").apply { mkdirs() }
        val custom = File(directory, "$key.jpg")
        val prefs = AppPreferences(context)

        try {
            prefs.saveCustomArtworkPath(station.channelId, custom.absolutePath)
            assertTrue(StationArtworkStore.hasDownloaded(context, station))

            val composer = SessionMetadataComposer(context, prefs)
            val actual = composer.stationArtworkUri(station)

            assertEquals(providerUri("custom", "$key.jpg"), actual)
            assertNull(actual.query)
            assertProviderImageUnavailable(actual)

            writeImage(custom, 512, 512)

            assertEquals(actual, composer.stationArtworkUri(station))
            assertProviderImageEquals(custom, actual)
        } finally {
            prefs.saveCustomArtworkPath(station.channelId, null)
            downloaded.delete()
            custom.delete()
        }
    }

    @Test
    fun stationArtworkResolvesWhenFilesDirPassesThroughAncestorSymlink() {
        val station = station()
        val tempRoot = java.nio.file.Files.createTempDirectory("art-ancestor-link-test").toFile()
        val realFiles = File(tempRoot, "real-files").apply { mkdirs() }
        val symlinkFiles = File(tempRoot, "linked-files")
        java.nio.file.Files.createSymbolicLink(symlinkFiles.toPath(), realFiles.toPath())

        val linkedContext = object : android.content.ContextWrapper(context) {
            override fun getFilesDir(): File = symlinkFiles
            override fun getApplicationContext(): Context = this
        }
        val linkedProvider = ArtworkContentProvider().apply {
            attachInfo(
                linkedContext,
                ProviderInfo().apply {
                    authority = ArtworkContentProvider.providerAuthority(linkedContext)
                }
            )
        }
        val stationDir = File(realFiles, "station-art").apply { mkdirs() }
        val file = File(stationDir, "${PlaylistM3uCodec.stableKey(station.channelId)}.jpg")
        writeImage(file, 563, 512)

        try {
            val uri = SessionMetadataComposer(linkedContext, AppPreferences(linkedContext))
                .stationArtworkUri(station)
            val actual = ParcelFileDescriptor.AutoCloseInputStream(
                linkedProvider.openFile(uri, "r")
            ).use { it.readBytes() }
            assertArrayEquals(file.readBytes(), actual)
        } finally {
            file.delete()
            stationDir.delete()
            symlinkFiles.delete()
            realFiles.delete()
            tempRoot.delete()
        }
    }

    @Test
    fun symlinkedStationImageInsideArtworkDirectoryIsStillRejected() {
        val station = station()
        val tempRoot = java.nio.file.Files.createTempDirectory("art-inner-link-test").toFile()
        val outside = File(tempRoot, "outside.jpg")
        writeImage(outside, 563, 512)

        val stationDir = File(context.filesDir.canonicalFile, "station-art").apply { mkdirs() }
        val link = File(stationDir, "${PlaylistM3uCodec.stableKey(station.channelId)}.jpg")
        link.delete()
        java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())

        try {
            val uri = SessionMetadataComposer(context, AppPreferences(context))
                .stationArtworkUri(station)
            assertProviderImageUnavailable(uri)
        } finally {
            link.delete()
            outside.delete()
            tempRoot.delete()
        }
    }

    @Test
    fun providerQueryReturnsOpenableColumnsAndEnforcesAuthorization() {
        val station = station()
        val file = writeStationImage(station, 563, 512)
        try {
            val uri = SessionMetadataComposer(context, AppPreferences(context))
                .stationArtworkUri(station)
            val cursor = provider.query(uri, null, null, null, null)
            requireNotNull(cursor).use {
                assertTrue(it.moveToFirst())
                assertEquals(file.name, it.getString(0))
                assertEquals(file.length(), it.getLong(1))
            }

            ShadowBinder.setCallingUid(context.applicationInfo.uid + 999)
            assertThrows(SecurityException::class.java) {
                provider.query(uri, null, null, null, null)
            }
        } finally {
            ShadowBinder.setCallingUid(context.applicationInfo.uid)
            file.delete()
        }
    }

    private fun stationUri(station: RadioStation): Uri =
        providerUri("station", PlaylistM3uCodec.stableKey(station.channelId))

    private fun providerUri(bucket: String, name: String): Uri =
        Uri.Builder()
            .scheme("content")
            .authority(ArtworkContentProvider.providerAuthority(context))
            .appendPath(bucket)
            .appendPath(name)
            .build()

    private fun assertProviderImageUnavailable(uri: Uri) {
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(uri, "r").use { }
        }
    }

    private fun assertProviderImageEquals(expected: File, uri: Uri) {
        val actual = ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(uri, "r"))
            .use { it.readBytes() }
        assertArrayEquals(expected.readBytes(), actual)
    }

    private fun station() = RadioStation(
        channelId = "artwork-uri-resolution-test",
        title = "Imported station",
        streamUri = "https://radio.example/live",
        category = "Playlist",
        sourceKind = CatalogSourceKind.USER_LIST,
        artworkLink = "https://logos.example/station.jpg"
    )

    private fun writeStationImage(
        station: RadioStation,
        width: Int,
        height: Int
    ): File {
        val directory = File(context.filesDir, "station-art").apply { mkdirs() }
        val file = File(directory, "${PlaylistM3uCodec.stableKey(station.channelId)}.jpg")
        writeImage(file, width, height)
        return file
    }

    private fun writeImage(file: File, width: Int, height: Int) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
