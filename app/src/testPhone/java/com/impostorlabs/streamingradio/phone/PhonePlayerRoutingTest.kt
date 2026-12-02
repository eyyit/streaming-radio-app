package com.impostorlabs.streamingradio.phone

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import com.impostorlabs.streamingradio.playback.PlaybackSignal
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(
    manifest = Config.NONE,
    sdk = [28],
    application = Application::class,
    qualifiers = "port"
)
class PhonePlayerRoutingTest {
    @Before fun isolatePlaybackState() {
        val context = RuntimeEnvironment.getApplication()
        StationCatalog.resetForTest()
        context.getSharedPreferences(AppPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("playlist_library", Context.MODE_PRIVATE)
            .edit().clear().putString("sources", "[]").commit()
        context.getSharedPreferences("phone_player", Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppPreferences(context).apply {
            onlineArtworkEnabled = false
            starredIds = emptySet()
            historyIds = emptyList()
        }
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
    }

    @After fun clearPlaybackState() {
        LivePlaybackHub.dispatch(PlaybackSignal.ClearAll)
        StationCatalog.resetForTest()
    }

    @Test fun phonePlayerOpensDirectlyWithoutFinishing() = verifyPlayerLaunch(null)

    @Test fun recreatedPhonePlayerStaysActive() = verifyPlayerLaunch(Bundle())

    private fun verifyPlayerLaunch(savedState: Bundle?) {
        val host = Robolectric.buildActivity(PhonePlayerActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            host.create(savedState)
            val activity = host.get()
            assertFalse("PhonePlayerActivity should remain active on launch", activity.isFinishing)
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            assertNotNull("PhonePlayerActivity must attach content", content)
            assertTrue("PhonePlayerActivity must populate its content", content.childCount > 0)
            assertNotNull(
                "PhonePlayerActivity must include the shared playback dock",
                content.findViewWithTag<View>("phone_primary_transport")
            )
            assertNull(
                "Portrait player launch must not redirect to another activity",
                shadowOf(activity).nextStartedActivity
            )
        } finally {
            host.destroy()
        }
    }
}
