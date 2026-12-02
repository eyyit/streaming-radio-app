package com.impostorlabs.streamingradio.playback

import android.content.Context
import com.impostorlabs.streamingradio.data.PlaylistM3uCodec
import com.impostorlabs.streamingradio.data.RadioStation
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StationArtworkPreloadPruneTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun previewSubsetDoesNotPruneUnrelatedStationArtwork() {
        val directory = File(context.filesDir, "station-art").apply { mkdirs() }
        val id = PlaylistM3uCodec.stableKey("unrelated-prune-test")
        val unrelated = File(directory, "$id.jpg")
        val unrelatedSample = File(directory, "$id-sample.jpg")
        val previewStation = RadioStation(
            channelId = "preview-only",
            title = "Preview",
            streamUri = "https://radio.invalid/live",
            category = ""
        )

        try {
            unrelated.writeText("retained artwork")
            unrelatedSample.writeText("retained sample")

            StationArtworkStore.pruneUnusedArtworkFiles(
                context, listOf(previewStation), pruneUnused = false
            )

            assertTrue("unrelated artwork stays cached", unrelated.exists())
            assertTrue("unrelated samples stay cached", unrelatedSample.exists())
        } finally {
            unrelated.delete()
            unrelatedSample.delete()
        }
    }
}
