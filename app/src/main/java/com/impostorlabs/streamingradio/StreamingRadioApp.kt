package com.impostorlabs.streamingradio

import android.app.Application
import android.os.Build
import android.view.KeyEvent
import com.impostorlabs.streamingradio.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

open class StreamingRadioApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.IS_AUTOMOTIVE) {
            AutomotiveUxGuard.initialize(this)
        }
        if (!"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            appScope.launch {
                runCatching { AppPreferences(this@StreamingRadioApp) }
            }
        }
    }

    open fun handleRemoteMediaButton(event: KeyEvent): Boolean = false
}
