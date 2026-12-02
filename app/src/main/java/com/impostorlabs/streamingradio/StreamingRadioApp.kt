package com.impostorlabs.streamingradio

import android.app.Application
import android.view.KeyEvent

open class StreamingRadioApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.IS_AUTOMOTIVE) {
            AutomotiveUxGuard.initialize(this)
        }
    }

    open fun handleRemoteMediaButton(event: KeyEvent): Boolean = false
}
