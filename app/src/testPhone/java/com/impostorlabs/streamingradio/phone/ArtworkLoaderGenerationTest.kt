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
