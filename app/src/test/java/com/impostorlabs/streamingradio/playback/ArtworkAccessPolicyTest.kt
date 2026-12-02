package com.impostorlabs.streamingradio.playback

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URI

class ArtworkAccessPolicyTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val authority = "com.impostorlabs.streamingradio.debug.artwork"
    private val id = "a".repeat(64)

    @Test
    fun acceptsOnlyExplicitProviderRoutes() {
        val supported = listOf(
            "track" to "$id.jpg",
            "station" to id,
            "station" to "$id-sample.jpg",
            "custom" to "$id.png",
            "custom" to "chosen-image.JPEG",
            "drawable" to "station_artwork_fallback"
        )

        supported.forEach { (category, name) ->
            assertEquals(
                category to name,
                ArtworkAccessPolicy.route("content://$authority/$category/$name", authority)
            )
        }
    }

    @Test
    fun rejectsCategoriesAndNamesTheProviderCannotServe() {
        listOf(
            "/logo/$id",
            "/icon/$id",
            "/muted/$id",
            "/unknown/$id",
            "/custom/$id",
            "/track/$id",
            "/station/${id.uppercase()}",
            "/custom/portrait.webp",
            "/track/portrait.gif",
            "/drawable/_private",
            "/drawable/StationArtwork",
            "/custom/${"a".repeat(189)}.png",
            "/drawable/${"a".repeat(129)}"
        ).forEach(::assertRejectedPath)
    }

    @Test
    fun acceptsFileVersionsAndStationSelectionVersions() {
        listOf(
            "/track/$id.jpg?m=0&s=8192",
            "/custom/$id.png?s=123&m=456",
            "/station/$id?v=0",
            "/station/$id?v=1",
            "/station/$id?v=9223372036854775807",
            "/station/$id?m=123&s=456&v=789",
            "/station/$id.jpg?m=123&s=456",
            "/drawable/station_artwork_fallback?m=1&s=2"
        ).forEach { path ->
            assertNotNull(
                path,
                ArtworkAccessPolicy.route("content://$authority$path", authority)
            )
        }
    }

    @Test
    fun rejectsInvalidOrAmbiguousCacheParameters() {
        listOf(
            "/station/$id?",
            "/station/$id?v=",
            "/station/$id?v=-1",
            "/station/$id?v=+1",
            "/station/$id?v=%31",
            "/station/$id?v=9223372036854775808",
            "/station/$id?v=1&v=2",
            "/station/$id?m=1&m=2",
            "/station/$id?s=1&s=2",
            "/station/$id?v=1&",
            "/station/$id?revision=1",
            "/station/$id?m=1=2",
            "/track/$id.jpg?v=1",
            "/custom/$id.png?v=1",
            "/drawable/station_artwork_fallback?v=1"
        ).forEach(::assertRejectedPath)
    }

    @Test
    fun supportedAddressesRetainTheirMimeTypes() {
        mapOf(
            "/station/$id" to "image/jpeg",
            "/station/$id-sample.jpg" to "image/jpeg",
            "/track/$id.jpg" to "image/jpeg",
            "/custom/chosen.JPEG" to "image/jpeg",
            "/custom/chosen.PNG" to "image/png",
            "/drawable/station_artwork_fallback" to "image/png"
        ).forEach { (path, mimeType) ->
            assertEquals(
                path,
                mimeType,
                ArtworkAccessPolicy.parseAddress(
                    "content://$authority$path",
                    authority
                )?.mimeType
            )
        }
    }

    @Test
    fun rejectsTraversalPrivatePathsAndCallerControlledSources() {
        listOf(
            "/custom/$id.png?p=/data/user/10/com.impostorlabs.streamingradio.debug/shared_prefs/preferences.xml",
            "/custom/$id.png?p=/sdcard/logo.png",
            "/station/$id?src=file:///data/private.xml",
            "/station/$id?src=content://$authority/station/$id",
            "/station/$id?src=https://attacker.example/logo.png",
            "/track/../$id.jpg",
            "/track/%2e%2e",
            "/custom/%2fdata%2fprivate.png",
            "/custom/..%5cprivate.png",
            "/custom/$id.png/extra",
            "/custom/$id.png#fragment",
            "//custom/$id.png",
            "/custom/"
        ).forEach(::assertRejectedPath)

        assertNull(
            ArtworkAccessPolicy.route("content://other.artwork/custom/$id.png", authority)
        )
        assertNull(
            ArtworkAccessPolicy.route("file://$authority/custom/$id.png", authority)
        )
    }

    @Test
    fun canonicalFileCheckAllowsArtworkAndRejectsPrivateSiblingExternalPaths() {
        val root = temporary.newFolder("station-custom")
        val art = File(root, "logo.png").apply { writeBytes(byteArrayOf(1)) }
        val privateDirectory = temporary.newFolder("shared_prefs")
        val secret = File(privateDirectory, "settings.xml").apply { writeText("secret") }
        val disguised = File(privateDirectory, "settings.png").apply { writeText("secret") }
        val sibling = temporary.newFolder("station-custom-sibling")
        val outside = File(sibling, "logo.png").apply { writeBytes(byteArrayOf(1)) }
        val external = File(temporary.newFolder("external"), "logo.png")
            .apply { writeBytes(byteArrayOf(1)) }
        val unsupported = File(root, "logo.webp").apply { writeBytes(byteArrayOf(1)) }

        assertEquals(art.canonicalFile, ArtworkAccessPolicy.allowedFile(art, listOf(root)))

        listOf(
            secret,
            disguised,
            outside,
            external,
            unsupported,
            File(root, "../shared_prefs/settings.png")
        ).forEach {
            assertNull(ArtworkAccessPolicy.allowedFile(it, listOf(root)))
        }

        art.writeBytes(byteArrayOf())
        assertNull(ArtworkAccessPolicy.allowedFile(art, listOf(root)))

        java.io.RandomAccessFile(art, "rw").use {
            it.setLength(ArtworkAccessPolicy.MAX_BYTES.toLong() + 1)
        }
        assertNull(ArtworkAccessPolicy.allowedFile(art, listOf(root)))
    }

    @Test
    fun enforcesNetworkSchemeAndByteBudget() {
        assertTrue(ArtworkAccessPolicy.httpsSource("https://images.example/logo.png"))

        val credentialedAddress = URI(
            "https",
            "fixture:invalid",
            "images.example",
            -1,
            "/logo.png",
            null,
            null
        ).toString()

        listOf(
            "http://images.example/logo.png",
            "file:///private",
            "content://other/private",
            credentialedAddress,
            "https:///logo",
            "https://example.com/logo#fragment"
        ).forEach {
            assertFalse(it, ArtworkAccessPolicy.httpsSource(it))
        }

        val exact = ByteArray(ArtworkAccessPolicy.MAX_BYTES)
        assertEquals(
            exact.size,
            ArtworkAccessPolicy.readBounded(ByteArrayInputStream(exact))?.size
        )
        assertNull(
            ArtworkAccessPolicy.readBounded(ByteArrayInputStream(ByteArray(exact.size + 1)))
        )
    }

    @Test
    fun opaqueKeysAreStableAndDoNotContainSourcePaths() {
        val key = ArtworkAccessPolicy.key("/private/station-custom/logo.png")
        assertTrue(key.matches(Regex("[a-f0-9]{64}")))
        assertEquals(key, ArtworkAccessPolicy.key("/private/station-custom/logo.png"))
        assertNotEquals(key, ArtworkAccessPolicy.key("/private/station-custom/other.png"))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ArtworkAccessPolicy.key("")
        )
    }

    @Test
    fun samplingBoundsBothDimensionsIncludingRoundingAndExtremeAspectRatios() {
        assertNull(ArtworkAccessPolicy.sampleSize(0, 100))
        assertNull(ArtworkAccessPolicy.sampleSize(100, -1))
        assertNull(ArtworkAccessPolicy.sampleSize(100, 100, 0))
        assertEquals(1, ArtworkAccessPolicy.sampleSize(1024, 1024))
        assertEquals(2, ArtworkAccessPolicy.sampleSize(1025, 1))
        assertEquals(4, ArtworkAccessPolicy.sampleSize(2049, 1))

        listOf(1 to Int.MAX_VALUE, Int.MAX_VALUE to 1, 8000 to 20).forEach { (width, height) ->
            val sample = ArtworkAccessPolicy.sampleSize(width, height)!!
            assertTrue((width - 1) / sample + 1 <= 1024)
            assertTrue((height - 1) / sample + 1 <= 1024)
        }
    }

    private fun assertRejectedPath(path: String) {
        assertNull(path, ArtworkAccessPolicy.route("content://$authority$path", authority))
    }
}
