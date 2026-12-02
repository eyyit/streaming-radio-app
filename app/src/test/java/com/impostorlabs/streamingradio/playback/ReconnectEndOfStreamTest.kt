package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.RadioStation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import java.time.Duration

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ReconnectEndOfStreamTest {
    private var playRequested = true
    private var playbackState = Player.STATE_READY
    private var mediaItem = MediaItem.Builder()
        .setMediaId("ch:eof-fixture")
        .setUri("https://radio.example/live")
        .build()
    private val transportCalls = mutableListOf<String>()
    private val listeners = mutableListOf<Player.Listener>()
    private val phases = mutableListOf<StreamRecoveryCoordinator.RecoveryPhase>()
    private var onTransportCall: ((String) -> Unit)? = null
    private lateinit var coordinator: StreamRecoveryCoordinator
    private lateinit var network: Network
    private lateinit var capabilities: NetworkCapabilities
    private lateinit var networkCallback: ConnectivityManager.NetworkCallback

    private val player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java)
    ) { proxy, method, arguments ->
        when (method.name) {
            "getPlayWhenReady" -> playRequested
            "getPlaybackState" -> playbackState
            "getCurrentMediaItem" -> mediaItem
            "addListener" -> {
                listeners.add(arguments!![0] as Player.Listener)
                null
            }
            "removeListener" -> {
                listeners.remove(arguments!![0] as Player.Listener)
                null
            }
            "stop", "seekToDefaultPosition", "prepare", "play" -> {
                transportCalls.add(method.name)
                onTransportCall?.invoke(method.name)
                null
            }
            "equals" -> proxy === arguments?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "EOF fixture player"
            else -> error("Unexpected player call: ${method.name}")
        }
    } as Player

    @Before
    fun setUp() {
        coordinator = StreamRecoveryCoordinator(connectedContext(), player) {
            phases.add(it)
        }
        coordinator.start()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<Player.Listener>(coordinator), listeners)
    }

    @After
    fun tearDown() {
        if (::coordinator.isInitialized) coordinator.stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Stopping must detach the player listener", listeners.isEmpty())
    }

    @Test
    fun cleanRelayDisconnectRejoinsLiveStreamAfterBackoff() {
        emitPlaybackState(Player.STATE_ENDED)
        assertTrue("EOF should not restart synchronously", transportCalls.isEmpty())

        advance(1_499L)
        assertTrue("Recovery must wait for the full backoff", transportCalls.isEmpty())
        advance(1L)
        assertEquals(expectedEofCalls(), transportCalls)
    }

    @Test
    fun pausedEndOfStreamDoesNotRestartAudio() {
        playRequested = false
        emitPlaybackState(Player.STATE_ENDED)
        advance(30_000L)
        assertTrue(transportCalls.isEmpty())
    }

    @Test
    fun automaticEndOfItemPauseRejoinsTheSameLiveStation() {
        playbackState = Player.STATE_IDLE
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        assertEquals(expectedEofCalls(), transportCalls)
    }

    @Test
    fun pauseDuringBackoffCancelsRecovery() {
        emitPlaybackState(Player.STATE_ENDED)
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        advance(30_000L)

        assertTrue(transportCalls.isEmpty())
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)
    }

    @Test
    fun noisyAudioPauseCancelsRecoveryUntilFreshPlaybackIntent() {
        emitNetworkError()
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF, coordinator.status)
        advance(1_000L)

        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)
        assertEquals(
            listOf(
                StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF,
                StreamRecoveryCoordinator.RecoveryPhase.HEALTHY
            ),
            phases
        )

        advance(500L)
        assertTrue("The cancelled retry must not reopen audio", transportCalls.isEmpty())

        networkCallback.onLost(network)
        networkCallback.onCapabilitiesChanged(network, capabilities)
        emitNetworkError()
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        emitPlaybackState(Player.STATE_ENDED)
        advance(30_000L)

        assertTrue("Network restoration and EOF cannot undo a noisy pause", transportCalls.isEmpty())
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)

        // A getter or metadata update alone is not a new playback-intent event.
        playRequested = true
        mediaItem = mediaItem.buildUpon()
            .setMediaId(RadioStation.artworkTaggedMediaId("ch:eof-fixture", "b".repeat(64)))
            .build()
        emitSelection()
        emitPlaybackState(Player.STATE_READY)
        emitPlaybackState(Player.STATE_ENDED)
        emitNetworkError()
        advance(30_000L)

        assertTrue("Recovery must remain paused until fresh intent", transportCalls.isEmpty())
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)

        emitPlayIntent(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        assertTrue("The intent callback itself must not restart playback", transportCalls.isEmpty())
        emitNetworkError()
        advance(1_499L)
        assertTrue("Fresh recovery must start with the initial delay", transportCalls.isEmpty())
        advance(1L)
        assertEquals(restartCalls, transportCalls)
    }

    @Test
    fun noisyAudioPauseCancelsPendingCleanEofRecovery() {
        emitPlaybackState(Player.STATE_ENDED)
        if (!BuildConfig.IS_AUTOMOTIVE) {
            assertEquals(StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF, coordinator.status)
        }
        advance(1_000L)
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        advance(30_000L)

        assertTrue("Clean EOF must respect the noisy-audio pause", transportCalls.isEmpty())
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)
    }

    @Test
    fun noisyAudioPauseCancelsPermanentFailureRecheck() {
        emitNetworkError(permanent = true)
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.FAILED_PERMANENT, coordinator.status)
        advance(24_999L)

        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
        advance(30_000L)

        assertTrue("A permanent-error recheck must also be cancelled", transportCalls.isEmpty())
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)
        assertEquals(
            listOf(
                StreamRecoveryCoordinator.RecoveryPhase.FAILED_PERMANENT,
                StreamRecoveryCoordinator.RecoveryPhase.HEALTHY
            ),
            phases
        )

        emitPlayIntent(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        emitNetworkError()
        advance(1_500L)
        assertEquals(restartCalls, transportCalls)
    }

    @Test
    fun noisyAudioPauseDuringPreparePreventsRecoveryFromCallingPlay() {
        onTransportCall = { command ->
            if (command == "prepare") {
                emitPlayIntent(
                    false,
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                )
            }
        }

        emitNetworkError()
        advance(1_500L)

        val interruptedCalls = listOf("stop", "seekToDefaultPosition", "prepare")
        assertEquals(interruptedCalls, transportCalls)
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.HEALTHY, coordinator.status)

        emitNetworkError()
        emitPlayIntent(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        networkCallback.onLost(network)
        networkCallback.onCapabilitiesChanged(network, capabilities)
        advance(30_000L)
        assertEquals(interruptedCalls, transportCalls)
    }

    @Test
    fun readyReplacementCancelsOldEndOfStreamRetry() {
        emitPlaybackState(Player.STATE_ENDED)
        emitPlaybackState(Player.STATE_READY)
        advance(30_000L)
        assertTrue(transportCalls.isEmpty())
    }

    @Test
    fun stoppedControllerCannotRestartPlayback() {
        emitPlaybackState(Player.STATE_ENDED)
        coordinator.stop()
        assertTrue(listeners.isEmpty())

        // A callback already captured by the player must also be harmless.
        coordinator.onPlaybackStateChanged(Player.STATE_ENDED)
        advance(30_000L)
        assertTrue(transportCalls.isEmpty())
    }

    @Test
    fun networkErrorUsesValidatedConnectivityAndRetriesOnBothPlatforms() {
        emitNetworkError()
        assertEquals(StreamRecoveryCoordinator.RecoveryPhase.BACKING_OFF, coordinator.status)
        assertTrue(transportCalls.isEmpty())

        advance(1_500L)
        assertEquals(restartCalls, transportCalls)
    }

    @Test
    fun artworkOnlyTransitionPreservesPendingRecovery() {
        emitNetworkError()
        val phaseBeforeArtwork = coordinator.status
        advance(1_000L)

        mediaItem = mediaItem.buildUpon()
            .setMediaId(
                RadioStation.artworkTaggedMediaId("ch:eof-fixture", "a".repeat(64))
            )
            .build()
        emitSelection()
        assertEquals(phaseBeforeArtwork, coordinator.status)

        advance(499L)
        assertTrue(transportCalls.isEmpty())
        advance(1L)
        assertEquals(restartCalls, transportCalls)
    }

    private fun emitSelection() {
        listeners.toList().forEach {
            it.onMediaItemTransition(mediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        }
    }

    private fun emitPlaybackState(state: Int) {
        playbackState = state
        listeners.toList().forEach { it.onPlaybackStateChanged(state) }
    }

    private fun emitPlayIntent(wanted: Boolean, reason: Int) {
        playRequested = wanted
        listeners.toList().forEach { it.onPlayWhenReadyChanged(wanted, reason) }
    }

    private fun emitNetworkError(permanent: Boolean = false) {
        playbackState = Player.STATE_IDLE
        val failure = PlaybackException(
            "Fixture connection failure",
            if (permanent) FileNotFoundException("Fixture missing stream") else null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        )
        listeners.toList().forEach { it.onPlayerError(failure) }
    }

    private fun advance(milliseconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds))
    }

    private fun expectedEofCalls(): List<String> =
        if (BuildConfig.IS_AUTOMOTIVE) emptyList() else restartCalls

    private fun connectedContext(): Context {
        val service = mock(ConnectivityManager::class.java)
        network = mock(Network::class.java)
        capabilities = mock(NetworkCapabilities::class.java)
        `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true)
        `when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(true)
        `when`(service.allNetworks).thenReturn(arrayOf(network))
        `when`(service.getNetworkCapabilities(network)).thenReturn(capabilities)
        doAnswer { invocation ->
            networkCallback = invocation.getArgument<ConnectivityManager.NetworkCallback>(1)
            null
        }.`when`(service).registerNetworkCallback(
            any(NetworkRequest::class.java),
            any(ConnectivityManager.NetworkCallback::class.java),
            any(Handler::class.java)
        )

        // Connectivity changes occur only when a test invokes the captured callback.
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this

            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) service
                else super.getSystemService(name)
        }
    }

    private companion object {
        val restartCalls = listOf("stop", "seekToDefaultPosition", "prepare", "play")
    }
}
