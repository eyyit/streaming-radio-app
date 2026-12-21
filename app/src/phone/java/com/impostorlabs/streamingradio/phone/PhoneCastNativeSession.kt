package com.impostorlabs.streamingradio.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaRouter2
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.mediarouter.media.MediaRouter
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlin.math.roundToInt
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.ui.BitmapArtworkLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Publishes receiver volume directly, independently of the MR2 group volume. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneCastNativeSession(
    private val context: Context,
    private val ownsMedia: () -> Boolean,
    private val playing: () -> Boolean,
    private val toggle: () -> Unit,
    private val current: () -> CastSession? = {
        CastContext.getSharedInstance(context).sessionManager.currentCastSession
    },
    private val routingId: (CastSession) -> String? = { cast ->
        if (Build.VERSION.SDK_INT < 30) null else MediaRouter2.getInstance(context).controllers
            .firstOrNull { controller -> controller.selectedRoutes.any {
                it.id.endsWith(":" + cast.castDevice?.deviceId)
            } }?.id
    },
    private val endSession: (Boolean) -> Unit = { stopReceiver ->
        CastContext.getSharedInstance(context).sessionManager.endCurrentSession(stopReceiver)
    },
    private val canDisconnectAndKeepPlaying: (CastSession) -> Boolean = {
        try {
            MediaRouter.getInstance(context).selectedRoute
                ?.mediaRouteDescriptor?.canDisconnectAndKeepPlaying() == true
        } catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastNativeSession", "Route capability unavailable", error)
            false
        }
    },
    private val ownsRemoteClient: (RemoteMediaClient?) -> Boolean = { client ->
        PhoneCastPolicy.ownsRemoteMedia(client?.mediaInfo?.customData?.optString("app"))
    },
    private val onDeviceChanged: () -> Unit = {},
    private val onUserEndedCast: () -> Unit = {},
    private val isProcessForeground: () -> Boolean = ::defaultProcessForeground
) {
    internal data class DisplaySnapshot(
        val receiverName: String,
        val title: String?,
        val stationId: String?
    )

    internal var session: MediaSession? = null
        private set
    internal var volume: VolumeProvider? = null
        private set
    private var publicationCast: CastSession? = null
    private var publicationClient: RemoteMediaClient? = null
    private var publicationDeviceId: String? = null
    private var publicationRouteId: String? = null
    private var pendingVolume: Double? = null
    private var pendingAt = 0L
    private val prefs = AppPreferences(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var artworkTask: Job? = null
    private var artworkGeneration = 0L
    private var artworkIdentity: List<String?>? = null
    private var artworkBitmap: Bitmap? = null
    private var nextArtworkAttemptMs = 0L
    private var observingPreferences = false
    private var publishedMetadata: MediaMetadata? = null
    private var lastNotificationSignature: NotificationSignature? = null
    private var foregroundStartDenied = false

    private data class NotificationSignature(
        val title: String,
        val receiverName: String,
        val detail: String?,
        val playing: Boolean,
        val onlineArtworkEnabled: Boolean,
        val artworkBitmapIdentity: Int,
        val sessionToken: MediaSession.Token?
    )
    private val artworkCache = object : LruCache<String, Bitmap>(1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val artworkPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == AppPreferences.KEY_ONLINE_ARTWORK) {
            val refresh = Runnable {
                clearArtwork()
                if (publicationCast != null) sync()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) refresh.run()
            else mainHandler.post(refresh)
        }
    }
    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onMetadataUpdated() = sync()
        override fun onStatusUpdated() = sync()
    }

    private fun clearArtwork() {
        artworkGeneration++
        artworkTask?.cancel()
        artworkTask = null
        artworkIdentity = null
        artworkBitmap = null
        nextArtworkAttemptMs = 0L
        artworkCache.evictAll()
    }

    private fun syncArtwork(cast: CastSession) {
        if (!prefs.onlineArtworkEnabled) {
            clearArtwork()
            return
        }
        val info = cast.remoteMediaClient?.mediaInfo
        val metadata = info?.metadata
        val uri = metadata?.images?.firstOrNull()?.url?.takeIf {
            runCatching { SafeHttp.checkedUrl(it.toString(), allowHttp = false) }.isSuccess
        }
        val identity = listOf(
            info?.customData?.optString("stationId"), info?.contentId,
            metadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE),
            metadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ARTIST),
            metadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ALBUM_TITLE),
            uri?.toString()
        )
        if (identity != artworkIdentity) {
            artworkGeneration++
            artworkTask?.cancel()
            artworkTask = null
            artworkBitmap = null
            nextArtworkAttemptMs = 0L
            artworkIdentity = identity
        }
        if (uri == null || artworkBitmap != null || artworkTask != null ||
            SystemClock.elapsedRealtime() < nextArtworkAttemptMs) return
        artworkCache.get(uri.toString())?.takeUnless { it.isRecycled }?.let {
            artworkBitmap = it
            return
        }
        val generation = artworkGeneration
        val client = publicationClient
        artworkTask = artworkScope.launch {
            val bitmap = try {
                withContext(Dispatchers.IO) {
                    if (!prefs.onlineArtworkEnabled) return@withContext null
                    val source = (BitmapArtworkLoader.loadStationPreview(context, uri) as? BitmapDrawable)
                        ?.bitmap ?: return@withContext null
                    if (source.isRecycled) return@withContext null
                    val edge = maxOf(source.width, source.height)
                    if (edge <= 256) source else Bitmap.createScaledBitmap(
                        source, (source.width * 256 / edge).coerceAtLeast(1),
                        (source.height * 256 / edge).coerceAtLeast(1), true
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (generation != artworkGeneration || artworkIdentity != identity ||
                currentOwned() !== cast || publicationClient !== client ||
                !prefs.onlineArtworkEnabled) return@launch
            artworkTask = null
            if (bitmap == null) {
                nextArtworkAttemptMs = SystemClock.elapsedRealtime() + 30_000L
            } else {
                artworkCache.put(uri.toString(), bitmap)
                artworkBitmap = bitmap
                // Publish through the same ownership and preference checks.
                mainHandler.post {
                    if (generation == artworkGeneration && currentOwned() === cast) sync()
                }
            }
        }
    }
    private val publicationListener = object : Cast.Listener() {
        override fun onVolumeChanged() { pendingVolume = null; sync() }
        override fun onDeviceNameChanged() { pendingVolume = null; sync(); onDeviceChanged() }
        override fun onApplicationMetadataChanged(applicationMetadata: ApplicationMetadata?) {
            sync()
            onDeviceChanged()
        }
        override fun onApplicationStatusChanged() {
            sync()
        }
    }

    // StreamingRadioService handles station searches from Android Auto.
    @android.annotation.SuppressLint("MissingOnPlayFromSearch")
    private inner class TransportCallback : MediaSession.Callback() {
        override fun onMediaButtonEvent(intent: Intent): Boolean {
            // Android 8.0 needs an explicit repeat guard for transport key presses.
            if (Build.VERSION.SDK_INT == 26 && intent.action == Intent.ACTION_MEDIA_BUTTON) {
                val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                if (event != null && mediaButton(event)) return true
            }
            return super.onMediaButtonEvent(intent)
        }

        override fun onPlay() = action("play")
        override fun onPause() = action("pause")
        override fun onStop() = action("stop")
        override fun onCustomAction(actionName: String, extras: android.os.Bundle?) {
            if (actionName == "disconnect" || actionName == "stop_casting") action(actionName)
        }
    }

    private fun owns(cast: CastSession): Boolean = ownsMedia() && ownsRemoteClient(cast.remoteMediaClient)

    internal fun displaySnapshot(): DisplaySnapshot? {
        val displayCast = currentOwned() ?: return null
        val publishedMediaInfo = displayCast.remoteMediaClient?.mediaInfo
        val publishedMetadata = publishedMediaInfo?.metadata
        val publishedStationId = publishedMediaInfo?.customData?.optString("stationId")
            ?.takeIf { it.isNotBlank() }
        return DisplaySnapshot(
            receiverName = displayCast.castDevice?.friendlyName?.takeIf { it.isNotBlank() } ?: "Casting",
            title = publishedMetadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE)
                ?.takeIf { it.isNotBlank() },
            stationId = publishedStationId
        )
    }

    fun sync() {
        val cast = try { current()?.takeIf { it.isConnected && owns(it) } }
        catch (error: RuntimeException) {
            android.util.Log.w("PhoneCastNativeSession", "Cast module unavailable", error)
            null
        }
        if (cast == null) {
            runCatching { publicationCast?.removeCastListener(publicationListener) }
            runCatching { publicationClient?.unregisterCallback(mediaCallback) }
            clearArtwork()
            publishedMetadata = null
            lastNotificationSignature = null
            if (observingPreferences) {
                prefs.stopObservingChanges(artworkPreferenceListener)
                observingPreferences = false
            }
            publicationCast = null
            publicationClient = null
            publicationDeviceId = null
            session?.release()
            session = null
            volume = null
            publicationRouteId = null
            pendingVolume = null
            foregroundStartDenied = false
            runCatching { context.stopService(Intent(context, PhoneCastPlaybackService::class.java)) }
            return
        }
        val receiverDeviceId = cast.castDevice?.deviceId
        val remote = cast.remoteMediaClient
        if (publicationCast !== cast || publicationClient !== remote || publicationDeviceId != receiverDeviceId) {
            clearArtwork()
        }
        if (!observingPreferences) {
            prefs.observeChanges(artworkPreferenceListener)
            observingPreferences = true
        }
        if (publicationCast !== cast) {
            runCatching { publicationCast?.removeCastListener(publicationListener) }
            publicationCast = cast
            pendingVolume = null
            cast.addCastListener(publicationListener)
        }
        if (publicationClient !== cast.remoteMediaClient || publicationDeviceId != receiverDeviceId) {
            pendingVolume = null
        }
        if (publicationClient !== remote) {
            runCatching { publicationClient?.unregisterCallback(mediaCallback) }
            publicationClient = remote
            runCatching { remote?.registerCallback(mediaCallback) }
        }
        publicationDeviceId = receiverDeviceId
        val routeControllerId = routingId(cast)
        val media = session ?: MediaSession(context, "PhoneCastNativeSession").also {
            session = it
            it.setCallback(TransportCallback())
        }
        val level = if (cast.isMute) 0 else (cast.volume * 50).roundToInt().coerceIn(0, 50)
        if (volume == null || publicationRouteId != routeControllerId) {
            pendingVolume = null
            publicationRouteId = routeControllerId
            volume = if (Build.VERSION.SDK_INT >= 30 && routeControllerId != null) {
                object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 50, level, routeControllerId) {
                    override fun onAdjustVolume(direction: Int) = adjust(direction)
                    override fun onSetVolumeTo(value: Int) = set(value)
                }
            } else {
                object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 50, level) {
                    override fun onAdjustVolume(direction: Int) = adjust(direction)
                    override fun onSetVolumeTo(value: Int) = set(value)
                }
            }
            media.setPlaybackToRemote(checkNotNull(volume))
        } else volume?.setCurrentVolume(level)
        syncArtwork(cast)
        val receiverMetadata = remote?.mediaInfo?.metadata
        val title = receiverMetadata
            ?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: cast.castDevice?.friendlyName ?: "Casting"
        val receiverName = cast.castDevice?.friendlyName ?: "Casting"
        val artist = receiverMetadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ARTIST)
            ?.takeIf { it.isNotBlank() }
        val album = receiverMetadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ALBUM_TITLE)
            ?.takeIf { it.isNotBlank() }
        val station = remote?.mediaInfo?.customData?.optString("stationName")
            ?.takeIf { it.isNotBlank() }
            ?: receiverMetadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_SUBTITLE)
                ?.takeIf { it.isNotBlank() }
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, receiverName)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, station)
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, remote?.mediaInfo?.customData?.optString("stationId"))
            .apply {
                if (prefs.onlineArtworkEnabled) artworkBitmap?.let {
                    putBitmap(MediaMetadata.METADATA_KEY_ART, it)
                    putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
                    putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, it)
                }
            }.build()
        publishedMetadata = metadata
        media.setMetadata(metadata)
        media.setSessionActivity(playerActivityPendingIntent())
        val isPlaying = playing()
        val state = PlaybackState.Builder().setActions(
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
            .setState(if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build()
        media.setPlaybackState(state)
        media.isActive = true
        val detail = listOfNotNull(artist, station, album).distinct().joinToString(" • ").ifBlank { null }
        val notificationSignature = NotificationSignature(
            title = title,
            receiverName = receiverName,
            detail = detail,
            playing = isPlaying,
            onlineArtworkEnabled = prefs.onlineArtworkEnabled,
            artworkBitmapIdentity = if (prefs.onlineArtworkEnabled) System.identityHashCode(artworkBitmap) else 0,
            sessionToken = media.sessionToken
        )
        if (PhoneCastPlaybackService.isForegroundActive) {
            foregroundStartDenied = false
            if (notificationSignature != lastNotificationSignature) {
                lastNotificationSignature = notificationSignature
                runCatching {
                    context.getSystemService(NotificationManager::class.java)
                        ?.notify(PhoneCastPlaybackService.NOTIFICATION_ID, notification())
                }
            }
        } else if (!foregroundStartDenied || isProcessForeground()) {
            try {
                lastNotificationSignature = null
                ContextCompat.startForegroundService(context, Intent(context, PhoneCastPlaybackService::class.java))
                lastNotificationSignature = notificationSignature
                foregroundStartDenied = false
            } catch (error: IllegalStateException) {
                // Includes ForegroundServiceStartNotAllowedException on API 31+.
                // Keep the owned session usable; retry once the app returns to foreground.
                foregroundStartDenied = true
                android.util.Log.w("PhoneCastNativeSession", "Foreground playback start denied", error)
            } catch (error: SecurityException) {
                foregroundStartDenied = true
                android.util.Log.w("PhoneCastNativeSession", "Foreground playback permission denied", error)
            }
        }
    }

    private companion object {
        fun defaultProcessForeground(): Boolean = try {
            val info = android.app.ActivityManager.RunningAppProcessInfo()
            android.app.ActivityManager.getMyMemoryState(info)
            info.importance in 1..android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: RuntimeException) {
            false
        }
    }

    internal fun adjust(direction: Int) = withOwned { cast ->
        when (direction) {
            AudioManager.ADJUST_MUTE -> cast.setMute(true)
            AudioManager.ADJUST_UNMUTE -> cast.setMute(false)
            AudioManager.ADJUST_TOGGLE_MUTE -> cast.setMute(!cast.isMute)
            AudioManager.ADJUST_RAISE, AudioManager.ADJUST_LOWER -> {
                if (cast.isMute) cast.setMute(false)
                val baseline = pendingVolume?.takeIf { SystemClock.elapsedRealtime() - pendingAt < 1000 }
                    ?: cast.volume
                requestVolume(cast, (baseline + direction / 50.0).coerceIn(0.0, 1.0))
            }
        }
    }

    internal fun set(value: Int) = withOwned { cast ->
        if (cast.isMute) cast.setMute(false)
        requestVolume(cast, value.coerceIn(0, 50) / 50.0)
    }

    private fun requestVolume(cast: CastSession, value: Double) {
        cast.volume = value
        pendingVolume = value
        pendingAt = SystemClock.elapsedRealtime()
    }

    private fun playerActivityPendingIntent(): PendingIntent = PendingIntent.getActivity(context, 1,
        Intent(context, PhonePlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun currentOwned(): CastSession? = try {
        current()?.takeIf { it === publicationCast && it.isConnected &&
            it.remoteMediaClient === publicationClient && it.castDevice?.deviceId == publicationDeviceId && owns(it) }
    } catch (error: RuntimeException) {
        android.util.Log.w("PhoneCastNativeSession", "Receiver ownership unavailable", error)
        null
    }

    fun mediaButton(event: android.view.KeyEvent): Boolean {
        if (currentOwned() == null) return false
        val command = when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> "pause"
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK -> if (playing()) "pause" else "play"
            else -> return false
        }
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) action(command)
        return true
    }

    private fun withOwned(block: (CastSession) -> Unit) {
        try {
            val cast = currentOwned() ?: return
            block(cast)
        } catch (error: Exception) {
            pendingVolume = null
            android.util.Log.e("PhoneCastNativeSession", "Receiver command failed", error)
        }
    }

    fun action(value: String?) = withOwned {
        when (value) {
            "play" -> if (!playing()) toggle()
            "pause" -> if (playing()) toggle()
            "stop" -> {
                onUserEndedCast()
                endSession(true)
            }
            "disconnect", "stop_casting" -> {
                val expected = routeAction(it)
                if (value == expected) {
                    // A non-forced SDK disconnect leaves playback running when
                    // another sender owns the receiver.
                    onUserEndedCast()
                    endSession(false)
                } else {
                    // Refresh controls when the published route action is stale.
                    sync()
                }
            }
        }
    }

    private fun routeAction(cast: CastSession): String =
        if (canDisconnectAndKeepPlaying(cast)) "disconnect" else "stop_casting"

    fun notification(): Notification {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("cast_playback", "Casting", NotificationManager.IMPORTANCE_LOW))
        val command = if (playing()) "pause" else "play"
        val intent = PendingIntent.getBroadcast(context, 0,
            Intent(context, PhoneCastNotificationReceiver::class.java).setAction(command),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val actionIcon = Icon.createWithResource(context,
            if (playing()) R.drawable.ic_transport_pause else R.drawable.ic_transport_play)
        val receiverName = currentOwned()?.castDevice?.friendlyName ?: "Casting"
        val metadata = if (currentOwned() != null) publishedMetadata else null
        val detail = listOfNotNull(
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION),
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        ).distinct().joinToString(" • ").ifBlank { null }
        return Notification.Builder(context, "cast_playback").setSmallIcon(R.drawable.ic_transport_play)
            .setContentTitle(metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Casting")
            .setContentText(receiverName)
            .setSubText(detail)
            .setLargeIcon(if (metadata != null && prefs.onlineArtworkEnabled) artworkBitmap else null)
            .setContentIntent(playerActivityPendingIntent())
            .setOngoing(playing()).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(actionIcon, if (playing()) "Pause" else "Play", intent).build())
            .setStyle(Notification.MediaStyle()
                .setMediaSession(session?.sessionToken).setShowActionsInCompactView(0)).build()
    }
}
