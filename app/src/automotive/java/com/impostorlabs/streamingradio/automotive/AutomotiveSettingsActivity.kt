// SPDX-License-Identifier: Apache-2.0
package com.impostorlabs.streamingradio.automotive

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Native media-host preferences entry; shares the parked player settings. */
@androidx.annotation.OptIn(UnstableApi::class)
class AutomotiveSettingsActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var management: RadioManagement
    private var closingManagement = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val host = FrameLayout(this).apply {
            setBackgroundColor(AutomotiveDesign.CANVAS)
        }
        setContentView(
            host,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        management = RadioManagement(this, scope, null, {}, host)
        val finishOnUserDismiss = {
            // Teardown also dismisses hosted screens; only user dismissal finishes.
            if (!closingManagement && !isFinishing && !isDestroyed) finish()
        }
        if (
            intent?.getStringExtra(StreamingRadioService.EXTRA_INITIAL_SCREEN) ==
            StreamingRadioService.SCREEN_BROWSE_DIRECTORY
        ) {
            management.browseDirectory(onChanged = {}, onClose = finishOnUserDismiss)
        } else {
            management.nativeSettings(finishOnUserDismiss)
        }
        onBackPressedDispatcher.addCallback(this) {
            if (management.handleBack()) return@addCallback
            isEnabled = false
            try {
                onBackPressedDispatcher.onBackPressed()
            } finally {
                isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        closingManagement = true
        scope.cancel()
        try {
            if (::management.isInitialized) management.close()
        } finally {
            super.onDestroy()
        }
    }
}
