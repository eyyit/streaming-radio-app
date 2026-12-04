package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ContentProviderController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper.shadowMainLooper
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class ArtworkLoaderGenerationTest {
    @Test fun staleSameUriLoadCannotReplaceReboundStationsFallback() {
        val context = RuntimeEnvironment.getApplication()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readsFinished = CountDownLatch(2)
        val authority = "artwork.generation.${UUID.randomUUID()}"
        val provider = BlockingArtworkProvider(entered, release, readsFinished)
        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            applicationInfo = context.applicationInfo
        }
        ContentProviderController.of(provider).create(providerInfo)
        val uri = Uri.parse("content://$authority/image")
        val firstFallback = PhoneStationArtwork("Alpha Radio")
        val reboundFallback = PhoneStationArtwork("Beta Radio")
        val staleResults = mutableListOf<Boolean>()
        val reboundResults = mutableListOf<Boolean>()
        val host = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = host.create().start().resume().visible().get()
        val target = ImageView(activity)
        try {
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = uri,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { staleResults.add(it) },
                animate = false,
                fallbackDrawable = firstFallback
            )
            assertTrue(
                "First request should enter the blocking provider",
                entered.await(5, TimeUnit.SECONDS)
            )

            // Rebind the same ImageView to another station advertising the same URI.
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = null,
                placeholderResId = android.R.color.transparent,
                target = target,
                animate = false
            )
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = uri,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { reboundResults.add(it) },
                animate = false,
                fallbackDrawable = reboundFallback
            )
            release.countDown()

            // The fallback is installed synchronously; wait for actual load completion.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((readsFinished.count > 0 || reboundResults.isEmpty()) &&
                System.nanoTime() < deadline
            ) {
                shadowMainLooper().idle()
                Thread.sleep(10)
            }
            shadowMainLooper().idle()

            assertEquals("Both provider reads must finish", 0L, readsFinished.count)
            assertEquals(listOf(false), reboundResults)
            assertTrue("A stale binding must not publish a result", staleResults.isEmpty())
            assertSame(
                "The rebound station's fallback must win after the stale request completes",
                reboundFallback,
                target.drawable
            )
        } finally {
            release.countDown()
            host.pause().stop().destroy()
        }
    }

    @Test fun repeatedIdenticalLoadDoesNotFlashPlaceholderOrReopenProvider() {
        val context = RuntimeEnvironment.getApplication()
        val authority = "artwork.stable.${UUID.randomUUID()}"
        val openCount = java.util.concurrent.atomic.AtomicInteger(0)
        val imageBytes = solidPngBytes(android.graphics.Color.CYAN)
        val provider = CountingImageProvider(openCount) { imageBytes }
        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            applicationInfo = context.applicationInfo
        }
        ContentProviderController.of(provider).create(providerInfo)
        val uri = Uri.parse("content://$authority/track/stable.png")
        val fallback1 = PhoneStationArtwork("Alpha Radio")
        val fallback2 = PhoneStationArtwork("Alpha Radio")
        val host = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = host.create().start().resume().visible().get()
        val target = ImageView(activity)
        val results = mutableListOf<Boolean>()
        try {
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = uri,
                fallback = null,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { results.add(it) },
                animate = false,
                fallbackDrawable = fallback1,
                showFallbackWhileLoading = true
            )
            awaitCondition { results.size == 1 }
            val loadedDrawable = target.drawable as android.graphics.drawable.BitmapDrawable
            assertEquals(1, openCount.get())

            // Re-binding the exact same request must not flash fallback2 or reopen the provider.
            repeat(5) {
                BitmapArtworkLoader.into(
                    scope = activity.lifecycleScope,
                    primary = uri,
                    fallback = null,
                    placeholderResId = android.R.color.transparent,
                    target = target,
                    onResult = { results.add(it) },
                    animate = false,
                    fallbackDrawable = fallback2,
                    showFallbackWhileLoading = true
                )
                assertSame(
                    "Repeated identical bind must keep displayed bitmap without flashing placeholder",
                    loadedDrawable,
                    target.drawable
                )
            }
            shadowMainLooper().idle()
            assertEquals("Provider must only be opened once for unchanged non-mutable artwork", 1, openCount.get())
            assertEquals(6, results.size)
            assertTrue(results.all { it })
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun repeatedMutableStationRebindRetainsDisplayedBitmapAndDetectsReplacements() {
        val context = RuntimeEnvironment.getApplication()
        val authority = "artwork.mutable.${UUID.randomUUID()}"
        val openCount = java.util.concurrent.atomic.AtomicInteger(0)
        var currentBytes = solidPngBytes(android.graphics.Color.GREEN)
        val provider = CountingImageProvider(openCount) { currentBytes }
        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            applicationInfo = context.applicationInfo
        }
        ContentProviderController.of(provider).create(providerInfo)
        val uri = Uri.parse("content://$authority/station/testkey")
        val host = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = host.create().start().resume().visible().get()
        val target = ImageView(activity)
        val results = mutableListOf<Boolean>()
        try {
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = uri,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { results.add(it) },
                animate = false,
                fallbackDrawable = PhoneStationArtwork("Station One"),
                showFallbackWhileLoading = true
            )
            awaitCondition { results.size == 1 }
            val firstDrawable = target.drawable as android.graphics.drawable.BitmapDrawable
            val firstBitmap = firstDrawable.bitmap
            assertEquals(android.graphics.Color.GREEN, firstBitmap.getPixel(4, 4))

            // Re-binding identical mutable URI with unchanged bytes must NOT flash placeholder or re-decode a new Bitmap.
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = uri,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { results.add(it) },
                animate = false,
                fallbackDrawable = PhoneStationArtwork("Station One"),
                showFallbackWhileLoading = true
            )
            assertSame(
                "Mutable revalidation must keep currently displayed bitmap instead of flashing placeholder",
                firstDrawable,
                target.drawable
            )
            awaitCondition { results.size == 2 }
            assertSame(
                "Unchanged mutable provider bytes must reuse existing Bitmap without churn",
                firstBitmap,
                (target.drawable as android.graphics.drawable.BitmapDrawable).bitmap
            )

            // When bytes actually change at the same mutable URI, the updated image must replace it.
            currentBytes = solidPngBytes(android.graphics.Color.RED)
            BitmapArtworkLoader.into(
                scope = activity.lifecycleScope,
                primary = null,
                fallback = uri,
                placeholderResId = android.R.color.transparent,
                target = target,
                onResult = { results.add(it) },
                animate = false,
                fallbackDrawable = PhoneStationArtwork("Station One"),
                showFallbackWhileLoading = true
            )
            awaitCondition { results.size == 3 }
            assertEquals(
                android.graphics.Color.RED,
                (target.drawable as android.graphics.drawable.BitmapDrawable).bitmap.getPixel(4, 4)
            )
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test fun launcherIconUsesBlueGradientBackgroundAndIncludesMonochromeLayer() {
        val context = RuntimeEnvironment.getApplication()
        val res = context.resources
        val bgDrawable = androidx.core.content.ContextCompat.getDrawable(
            context,
            com.impostorlabs.streamingradio.R.drawable.ic_launcher_background
        )
        assertTrue(
            "Launcher background must be a VectorDrawable gradient, not a solid shape",
            bgDrawable != null && bgDrawable !is android.graphics.drawable.GradientDrawable
        )

        var rootTag: String? = null
        val gradientColors = mutableListOf<Int>()
        fun collectColors(xmlResId: Int) {
            val xml = res.getXml(xmlResId)
            try {
                var event = xml.eventType
                while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        if (rootTag == null) rootTag = xml.name
                        for (i in 0 until xml.attributeCount) {
                            val attrName = xml.getAttributeName(i)
                            if (attrName == "fillColor") {
                                val nestedId = xml.getAttributeResourceValue(i, 0)
                                if (nestedId != 0) collectColors(nestedId)
                            } else if (attrName == "color") {
                                val colorVal = xml.getAttributeIntValue(i, 0)
                                if (colorVal != 0) gradientColors += colorVal
                            }
                        }
                    }
                    event = xml.next()
                }
            } finally {
                xml.close()
            }
        }
        collectColors(com.impostorlabs.streamingradio.R.drawable.ic_launcher_background)
        assertEquals("Launcher background root must be <vector>", "vector", rootTag)
        assertTrue(
            "Launcher background must define blue gradient color stops, got=${gradientColors.map { Integer.toHexString(it) }}",
            gradientColors.count { c -> android.graphics.Color.blue(c) > android.graphics.Color.red(c) + 40 } >= 2
        )
        assertTrue(
            "Launcher background must never revert to solid #FF121212 black",
            gradientColors.none { it == 0xFF121212.toInt() }
        )

        val parser = res.getXml(com.impostorlabs.streamingradio.R.mipmap.ic_launcher)
        var hasMonochrome = false
        try {
            var event = parser.eventType
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "monochrome") {
                    hasMonochrome = true
                    break
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        assertTrue("Adaptive launcher icon must declare a <monochrome> layer", hasMonochrome)
    }

    @Test fun framedArtworkDrawablePreservesBitmapDrawableAndEdgeMatchesSmallOrWideLogos() {
        val res = RuntimeEnvironment.getApplication().resources

        // 1. Wide banner logo (e.g. NTS 1 / Kiosk Radio 200x60) frames with edge-matched backdrop.
        val wide = android.graphics.Bitmap.createBitmap(200, 60, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(20, 30, 120))
        }
        val wideDrawable = com.impostorlabs.streamingradio.ui.FramedArtworkDrawable(res, wide)
        val asDrawable: android.graphics.drawable.Drawable = wideDrawable
        assertTrue(asDrawable is android.graphics.drawable.BitmapDrawable)
        assertSame(wide, wideDrawable.bitmap)
        assertEquals(-1, wideDrawable.intrinsicWidth)
        assertEquals(-1, wideDrawable.intrinsicHeight)
        assertTrue("Wide banner logo must use edge-matched framing", wideDrawable.shouldFrameForBoundsForTest(120, 120))
        assertEquals(android.graphics.Color.rgb(20, 30, 120), wideDrawable.backdropColorForTest)

        // 2. Full-bleed large square cover (512x512 opaque) fills edge-to-edge without extra framing.
        val square = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(25, 25, 25))
        }
        val squareDrawable = com.impostorlabs.streamingradio.ui.FramedArtworkDrawable(res, square)
        assertTrue(
            "Full-bleed opaque 512x512 square cover must draw edge-to-edge",
            !squareDrawable.shouldFrameForBoundsForTest(400, 400)
        )

        // 3. Small transparent-edge logo (48x48) frames cleanly in hero square with opaque stage color.
        val small = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888)
        small.eraseColor(android.graphics.Color.TRANSPARENT)
        for (x in 16..32) {
            for (y in 16..32) {
                small.setPixel(x, y, android.graphics.Color.rgb(210, 40, 40))
            }
        }
        val smallDrawable = com.impostorlabs.streamingradio.ui.FramedArtworkDrawable(res, small)
        assertTrue("Small transparent-edge logo must frame cleanly", smallDrawable.shouldFrameForBoundsForTest(300, 300))
        assertEquals("Stage backdrop must be opaque", 255, android.graphics.Color.alpha(smallDrawable.backdropColorForTest))

        val drawTarget = android.graphics.Bitmap.createBitmap(120, 120, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(drawTarget)
            wideDrawable.setBounds(0, 0, 120, 120)
            wideDrawable.draw(canvas)
            squareDrawable.setBounds(0, 0, 120, 120)
            squareDrawable.draw(canvas)
            smallDrawable.setBounds(0, 0, 120, 120)
            smallDrawable.draw(canvas)
        } finally {
            drawTarget.recycle()
            wide.recycle()
            square.recycle()
            small.recycle()
        }
    }

    @Test fun crossfadeArtworkDrawableDissolvesOverPreviousWithoutBlankFlashAndUnwraps() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java)
        val activity = host.create().start().resume().visible().get()
        val view = ImageView(activity)
        activity.setContentView(view)
        val first = PhoneStationArtwork("Alpha Radio")
        val second = PhoneStationArtwork("Beta Radio")
        try {
            view.setImageDrawable(first)
            com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable.transition(
                target = view,
                next = second,
                durationMs = 380L
            )
            assertTrue(
                "Animated transition must wrap previous + target in CrossfadeArtworkDrawable",
                view.drawable is com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable
            )
            assertEquals("View alpha must never be zeroed during dissolve", 1f, view.alpha, 0.001f)
            assertSame(
                "unwrap() must expose the target drawable immediately for same-image checks",
                second,
                com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable.unwrap(view.drawable)
            )
            com.impostorlabs.streamingradio.ui.CrossfadeArtworkDrawable.finishOn(view)
            assertSame(
                "finishOn() must unwrap directly to the target drawable",
                second,
                view.drawable
            )
        } finally {
            host.pause().stop().destroy()
        }
    }

    private fun awaitCondition(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            shadowMainLooper().idle()
            Thread.sleep(10)
        }
        shadowMainLooper().idle()
        assertTrue("Timed out waiting for artwork condition", predicate())
    }

    private fun solidPngBytes(color: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return try {
            java.io.ByteArrayOutputStream().use { out ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private class CountingImageProvider(
        private val openCount: java.util.concurrent.atomic.AtomicInteger,
        private val bytesProvider: () -> ByteArray
    ) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            openCount.incrementAndGet()
            val tmp = java.io.File.createTempFile("art-test-", ".png", context!!.cacheDir)
            tmp.writeBytes(bytesProvider())
            return ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private class BlockingArtworkProvider(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
        private val readsFinished: CountDownLatch
    ) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/png"
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            entered.countDown()
            try {
                check(release.await(5, TimeUnit.SECONDS)) {
                    "Test did not release artwork read"
                }
                throw FileNotFoundException("Synthetic unavailable artwork")
            } finally {
                readsFinished.countDown()
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?
        ) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ) = 0
    }
}
