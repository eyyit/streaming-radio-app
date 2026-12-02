package com.impostorlabs.streamingradio.playback

import android.content.Context
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StationArtworkPreviewAttemptTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun failedPreviewLeavesServiceArtworkAttemptAvailable() = runBlocking {
        val station = RadioStation(
            channelId = "preview-attempt-test",
            title = "X",
            streamUri = "https://radio.invalid/live",
            category = ""
        )
        val id = PlaylistM3uCodec.stableKey(station.channelId)
        val checked = context.getSharedPreferences(
            "station_artwork_checks", Context.MODE_PRIVATE
        )
        val prefs = AppPreferences(context)
        val previousOnlineArtwork = prefs.onlineArtworkEnabled
        prefs.onlineArtworkEnabled = true
        StationArtworkStore.beginServiceLaunch()

        try {
            // Avoid mistaking search-version initialization for a completed lookup.
            assertTrue(checked.edit().clear().putInt("search-version", 3).commit())
            assertFalse(checked.contains(id))

            // One-character titles and absent artwork links require no network work.
            StationArtworkStore.preloadPreview(context, listOf(station)) {
                throw AssertionError("An empty lookup must not publish artwork")
            }
            assertTrue("preview completes its lookup", checked.getLong(id, 0L) > 0L)

            assertTrue(checked.edit().remove(id).commit())
            StationArtworkStore.preload(context, listOf(station), pruneUnused = false) {
                throw AssertionError("An empty lookup must not publish artwork")
            }
            assertTrue("service gets its own failed lookup", checked.getLong(id, 0L) > 0L)

            assertTrue(checked.edit().remove(id).commit())
            StationArtworkStore.preload(context, listOf(station), pruneUnused = false) {
                throw AssertionError("A completed attempt must not publish artwork")
            }
            assertFalse("service attempts each station once per launch", checked.contains(id))
        } finally {
            checked.edit().clear().commit()
            prefs.onlineArtworkEnabled = previousOnlineArtwork
            StationArtworkStore.beginServiceLaunch()
        }
    }
}
