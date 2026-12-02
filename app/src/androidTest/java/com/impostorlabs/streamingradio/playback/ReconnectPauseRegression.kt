package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.content.ContextWrapper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.lang.reflect.Proxy

/** Runs on the instrumentation main thread; no player or network is opened. */
@UnstableApi
object ReconnectPauseRegression {
    fun run(context: Context) {
        var wanted = true
        var state = Player.STATE_BUFFERING
        val calls = mutableListOf<String>()
        val player = Proxy.newProxyInstance(
            Player::class.java.classLoader, arrayOf(Player::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPlayWhenReady" -> wanted
                "getPlaybackState" -> state
                "getCurrentMediaItem" -> null
                "addListener", "removeListener" -> null
                "stop", "seekToDefaultPosition", "prepare", "play" -> {
                    calls += method.name
                    null
                }
                else -> error("Unexpected player call: ${method.name}")
            }
        } as Player
        val reported = mutableListOf<StreamRecoveryCoordinator.RecoveryPhase>()
        val isolatedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
        }
        val coordinator = StreamRecoveryCoordinator(isolatedContext, player) { reported += it }
        val failure = PlaybackException(
            "Fixture connection failure", null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        )
        try {
            coordinator.start()
            coordinator.onPlayerError(failure)
            check(coordinator.status != StreamRecoveryCoordinator.RecoveryPhase.HEALTHY)
            wanted = false
            coordinator.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            check(coordinator.status == StreamRecoveryCoordinator.RecoveryPhase.HEALTHY) {
                "Explicit pause must clear the previous connection complaint"
            }
            check(reported.last() == StreamRecoveryCoordinator.RecoveryPhase.HEALTHY)
            state = Player.STATE_IDLE
            coordinator.onPlaybackStateChanged(state)
            check(coordinator.status == StreamRecoveryCoordinator.RecoveryPhase.HEALTHY)
            wanted = true
            coordinator.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            check(calls.isEmpty()) {
                "A transport resume callback must not itself restart the player"
            }
            coordinator.onPlayerError(failure)
            check(coordinator.status == StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF)
            coordinator.stop()
            coordinator.onPlayerError(failure)
            check(coordinator.status == StreamRecoveryCoordinator.RecoveryPhase.HEALTHY)
            check(calls.isEmpty()) { "Stopped recovery must ignore callbacks" }
        } finally {
            coordinator.stop()
        }
    }
}
