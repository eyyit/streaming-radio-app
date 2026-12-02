package com.impostorlabs.streamingradio.playback

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log

/** Instrumentation entry point for Phone on-device TLS SNI & release-path pinning verification. */
class PinnedTlsSniInstrumentation : Instrumentation() {
    private var liveHttpsUrl: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        liveHttpsUrl = arguments?.getString("liveHttpsUrl")
        start()
    }

    override fun onStart() {
        val result = runCatching {
            PinnedTlsSniRegression.run(this, liveHttpsUrl = liveHttpsUrl)
        }
        finish(
            if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply {
                putString(
                    "stream",
                    result.getOrElse { Log.getStackTraceString(it) }
                )
            }
        )
    }
}
