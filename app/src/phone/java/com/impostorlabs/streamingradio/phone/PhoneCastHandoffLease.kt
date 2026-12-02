package com.impostorlabs.streamingradio.phone

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.playback.StreamingRadioService

/** Holds a playback connection for one transfer and releases it when resolved. */
class PhoneCastHandoffLease internal constructor(
    connection: ListenableFuture<MediaController>,
    executor: java.util.concurrent.Executor
) {
    private val transferConnection = connection
    private val transferExecutor = executor
    private var transferClosed = false

    fun confirm(uri: String, stationId: String, onHandoff: (Boolean) -> Unit) {
        transferConnection.addListener({
            if (transferClosed) return@addListener
            try {
                val transferController = transferConnection.get()
                val transferMedia = transferController.currentMediaItem
                if (transferMedia?.mediaId?.let(RadioStation::parseChannelId) == stationId &&
                    transferMedia.localConfiguration?.uri?.toString() == uri) {
                    val playbackRequestedBeforeTransfer = transferController.playWhenReady
                    transferController.pause()
                    if (!transferController.playWhenReady) {
                        onHandoff(playbackRequestedBeforeTransfer)
                    }
                }
            } catch (_: Exception) {
                // Leave the receiver paused when local playback cannot be confirmed.
            } finally {
                close()
            }
        }, transferExecutor)
    }

    fun resume(uri: String, stationId: String) {
        transferConnection.addListener({
            if (transferClosed) return@addListener
            try {
                val transferController = transferConnection.get()
                val transferMedia = transferController.currentMediaItem
                if (transferMedia?.mediaId?.let(RadioStation::parseChannelId) == stationId &&
                    transferMedia.localConfiguration?.uri?.toString() == uri &&
                    !transferController.playWhenReady) {
                    transferController.play()
                }
            } catch (_: Exception) {
                // Resume requires a usable connection to the matching local media.
            } finally {
                close()
            }
        }, transferExecutor)
    }

    fun close() {
        if (transferClosed) return
        transferClosed = true
        MediaController.releaseFuture(transferConnection)
    }

    companion object {
        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        fun connect(context: Context): PhoneCastHandoffLease {
            val transferContext = context.applicationContext
            val transferFuture = MediaController.Builder(
                transferContext,
                SessionToken(
                    transferContext,
                    ComponentName(transferContext, StreamingRadioService::class.java)
                )
            ).buildAsync()
            return PhoneCastHandoffLease(
                transferFuture,
                ContextCompat.getMainExecutor(transferContext)
            )
        }
    }
}
