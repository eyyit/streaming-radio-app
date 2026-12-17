/*
 * Copyright 2026 Impostor Labs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.impostorlabs.streamingradio.playback

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.impostorlabs.streamingradio.BuildConfig
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog

/**
 * Handles MediaLibrarySession callbacks (controller access, browse tree, search,
 * media-button navigation, custom commands, and playback resumption/selection)
 * on behalf of [StreamingRadioService].
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class StreamingRadioLibraryCallback(
    private val host: Host,
    private val logTag: String
) : MediaLibrarySession.Callback {

    internal interface Host {
        val isStopped: Boolean
        val catalog: StationCatalog?
        val subscriptions: MutableMap<MediaSession.ControllerInfo, MutableSet<String>>

        fun controllerAccess(controller: MediaSession.ControllerInfo): MediaControllerAccessPolicy.Access
        fun onControllerConnected(controller: MediaSession.ControllerInfo) {}
        fun onControllerDisconnected(controller: MediaSession.ControllerInfo) {}
        fun sessionCommands(
            access: MediaControllerAccessPolicy.Access,
            isNotification: Boolean,
            isAndroidAuto: Boolean = false
        ): SessionCommands
        fun playerCommands(
            access: MediaControllerAccessPolicy.Access,
            isNotification: Boolean,
            isAndroidAuto: Boolean = false
        ): Player.Commands
        fun transportButtons(): List<CommandButton>
        fun customCommandAllowed(access: MediaControllerAccessPolicy.Access, action: String): Boolean
        fun dispatchCustomAction(action: String, args: Bundle): SessionResult
        fun resolver(controller: MediaSession.ControllerInfo? = null): BrowseTreeResolver
        fun stationForMediaId(mediaId: String?): RadioStation?
        fun searchStations(query: String): List<RadioStation>
        fun ensureDiscoverLoaded()
        fun loadDiscoverChildren(
            browser: MediaSession.ControllerInfo,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>>
        fun navigateStationOrder(delta: Int): Boolean
        fun handleRemoteMediaButton(event: KeyEvent): Boolean
        fun rememberArtworkPage(
            browser: MediaSession.ControllerInfo,
            parentId: String,
            items: List<MediaItem>
        )
        fun forgetArtworkPage(browser: MediaSession.ControllerInfo, parentId: String?)
        fun resolveResumption(isForPlayback: Boolean): MediaSession.MediaItemsWithStartPosition
        fun resolveSelection(
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
            controller: MediaSession.ControllerInfo? = null
        ): MediaSession.MediaItemsWithStartPosition
    }

    @Suppress("DEPRECATION")
    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        if (host.isStopped) {
            return MediaSession.ConnectionResult.reject()
        }
        val access = host.controllerAccess(controller)
        if (!access.controlPlayback && !BuildConfig.IS_AUTOMOTIVE) {
            return MediaSession.ConnectionResult.reject()
        }
        val isNotification = session.isMediaNotificationController(controller)
        val isAndroidAuto = AndroidAutoHost.isAndroidAutoController(controller)
        host.onControllerConnected(controller)
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(host.sessionCommands(access, isNotification, isAndroidAuto))
            .setAvailablePlayerCommands(host.playerCommands(access, isNotification, isAndroidAuto))
            .setCustomLayout(
                if (access.controlPlayback) host.transportButtons() else emptyList()
            )
            .build()
    }

    override fun onDisconnected(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ) {
        host.subscriptions.remove(controller)
        host.forgetArtworkPage(controller, null)
        host.onControllerDisconnected(controller)
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent
    ): Boolean {
        val allowed = !host.isStopped &&
            (BuildConfig.IS_AUTOMOTIVE || host.controllerAccess(controllerInfo).controlPlayback)
        val event = if (intent.action == Intent.ACTION_MEDIA_BUTTON) {
            mediaKeyEvent(intent)
        } else {
            null
        }
        if (BuildConfig.IS_AUTOMOTIVE && event != null) {
            Log.i(
                logTag,
                "AAOS media button: key=${event.keyCode} action=${event.action} " +
                    "repeat=${event.repeatCount} pkg=${controllerInfo.packageName} " +
                    "uid=${controllerInfo.uid} trusted=${controllerInfo.isTrusted} " +
                    "allowed=$allowed"
            )
        }
        if (!allowed) return true
        if (intent.action != Intent.ACTION_MEDIA_BUTTON || event == null) return false
        if (BuildConfig.IS_AUTOMOTIVE) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT,
                KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
                KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> 1
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
                KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> -1
                else -> 0
            }
            if (delta != 0) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    host.navigateStationOrder(delta)
                }
                return true
            }
        }
        return host.handleRemoteMediaButton(event)
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        val access = host.controllerAccess(controller)
        if (host.isStopped || !host.customCommandAllowed(access, customCommand.customAction)) {
            return Futures.immediateFuture(
                SessionResult(SessionError.ERROR_PERMISSION_DENIED)
            )
        }
        return Futures.immediateFuture(
            host.dispatchCustomAction(customCommand.customAction, args)
        )
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        val tree = host.resolver(browser)
        if (params?.isRecent == true) {
            val recentParams = LibraryParams.Builder()
                .setRecent(true)
                .setExtras(tree.rootExtras())
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(tree.recentRoot(), recentParams))
        }
        val rootParams = LibraryParams.Builder().setExtras(tree.rootExtras()).build()
        return Futures.immediateFuture(LibraryResult.ofItem(tree.root(), rootParams))
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        val matches = host.searchStations(query)
        session.notifySearchResultChanged(browser, query, matches.size, params)
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        if (page < 0 || pageSize <= 0) {
            return libraryError(SessionError.ERROR_BAD_VALUE)
        }
        val tree = host.resolver(browser)
        val matches = host.searchStations(query)
        val items = BrowsePage.map(matches, page, pageSize) { station ->
            val scope = if (host.catalog?.findById(station.channelId) != null) {
                StreamingRadioService.ROUTE_CATALOG
            } else {
                StreamingRadioService.ROUTE_DISCOVER
            }
            tree.stationItem(station, scope)
        }
        return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        val item = host.resolver(browser).item(mediaId)
            ?: return libraryError(SessionError.ERROR_BAD_VALUE)
        return Futures.immediateFuture(LibraryResult.ofItem(item, null))
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        if (page < 0 || pageSize <= 0) {
            return libraryError(SessionError.ERROR_BAD_VALUE)
        }
        val tree = host.resolver(browser)
        val canonicalParent = tree.canonicalParent(parentId)
        if (canonicalParent == StreamingRadioService.ROUTE_DISCOVER) {
            return host.loadDiscoverChildren(browser, page, pageSize, params)
        }
        val items = tree.children(parentId, page, pageSize)
            ?: return libraryError(SessionError.ERROR_BAD_VALUE)
        host.rememberArtworkPage(browser, parentId, items)
        return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
    }

    override fun onSubscribe(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        params: LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        val tree = host.resolver(browser)
        val canonicalParent = tree.canonicalParent(parentId)
        val items = tree.children(parentId, 0, Int.MAX_VALUE)
            ?: return libraryError(SessionError.ERROR_BAD_VALUE)
        host.subscriptions.getOrPut(browser) { LinkedHashSet() }.add(parentId)
        session.notifyChildrenChanged(browser, parentId, items.size, params)
        if (canonicalParent == StreamingRadioService.ROUTE_DISCOVER) {
            host.ensureDiscoverLoaded()
        }
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onUnsubscribe(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String
    ): ListenableFuture<LibraryResult<Void>> {
        if (host.isStopped || !host.controllerAccess(browser).controlPlayback) {
            return libraryError(SessionError.ERROR_PERMISSION_DENIED)
        }
        host.subscriptions[browser]?.let { parents ->
            parents.remove(parentId)
            if (parents.isEmpty()) host.subscriptions.remove(browser)
        }
        host.forgetArtworkPage(browser, parentId)
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (host.isStopped || !host.controllerAccess(controller).controlPlayback) {
            return deniedPlayback()
        }
        return selectionFuture { host.resolveResumption(isForPlayback) }
    }

    @Deprecated("Deprecated in Media3")
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        onPlaybackResumption(mediaSession, controller, isForPlayback = true)

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (host.isStopped || !host.controllerAccess(controller).controlPlayback) {
            return deniedPlayback()
        }
        return selectionFuture {
            host.resolveSelection(mediaItems, startIndex, startPositionMs, controller)
        }
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>
    ): ListenableFuture<List<MediaItem>> {
        if (host.isStopped || !host.controllerAccess(controller).controlPlayback) {
            return deniedPlayback()
        }
        return try {
            val tree = host.resolver(controller)
            val parent = tree.activeParent()
            val resolved = mediaItems.map { request ->
                val station = host.stationForMediaId(tree.canonicalParent(request.mediaId))
                    ?: throw IllegalArgumentException("Unknown station")
                tree.stationItem(station, parent)
            }
            Futures.immediateFuture(resolved)
        } catch (failure: Exception) {
            Futures.immediateFailedFuture(failure)
        }
    }

    @Suppress("DEPRECATION")
    private fun mediaKeyEvent(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        }

    private fun <T : Any> libraryError(code: Int): ListenableFuture<LibraryResult<T>> =
        Futures.immediateFuture(LibraryResult.ofError<T>(code))

    private fun <T> deniedPlayback(): ListenableFuture<T> =
        Futures.immediateFailedFuture(SecurityException("Playback access denied"))

    private fun selectionFuture(
        resolve: () -> MediaSession.MediaItemsWithStartPosition
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        try {
            Futures.immediateFuture(resolve())
        } catch (failure: Exception) {
            Futures.immediateFailedFuture(failure)
        }
}
