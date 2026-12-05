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

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tracks visible browse pages per connected controller and coordinates bounded
 * background preloading of station artwork without aborting active batches unnecessarily.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class StationArtworkPageCoordinator(
    private val context: Context,
    private val scopeProvider: () -> CoroutineScope,
    private val isStopped: () -> Boolean,
    private val isOnlineArtworkEnabled: () -> Boolean,
    private val libraryDependenciesAvailable: () -> Boolean,
    private val catalogProvider: () -> StationCatalog?,
    private val currentStationProvider: () -> RadioStation?,
    private val validStation: (RadioStation?) -> RadioStation?,
    private val stationForMediaId: (String?) -> RadioStation?,
    private val activeCollectionMembers: () -> List<RadioStation>,
    private val playerLooperProvider: () -> Looper?,
    private val onStationArtworkReady: (RadioStation) -> Unit,
    private val batchSize: Int,
    private val logTag: String
) {
    private data class VisibleArtworkPage(
        val parentId: String,
        val channelIds: List<String>
    )

    private val visibleArtworkPages =
        LinkedHashMap<MediaSession.ControllerInfo, VisibleArtworkPage>()
    private var artworkRequests: Channel<Unit>? = null
    private var artworkObservationJob: Job? = null
    private var artworkBatchJob: Job? = null

    fun start() {
        if (artworkRequests != null) return
        val requests = Channel<Unit>(Channel.CONFLATED)
        artworkRequests = requests
        artworkObservationJob = scopeProvider().launch {
            var runningCandidateIds: Set<String> = emptySet()
            var hasRunOnce = false
            for (@Suppress("UNUSED_VARIABLE") request in requests) {
                if (hasRunOnce) {
                    // Let station-switch cube transitions settle before starting/restarting preload.
                    delay(450L)
                }
                if (isStopped() || !isOnlineArtworkEnabled()) {
                    artworkBatchJob?.cancelAndJoin()
                    artworkBatchJob = null
                    runningCandidateIds = emptySet()
                    continue
                }

                val candidates = candidates()
                if (candidates.isEmpty()) {
                    artworkBatchJob?.cancelAndJoin()
                    artworkBatchJob = null
                    runningCandidateIds = emptySet()
                    continue
                }
                val candidateIds = candidates.mapTo(linkedSetOf()) { it.channelId }
                // Keep an already-running preload batch alive when all requested stations are
                // already included, so station changes do not abort ongoing logo discovery.
                if (artworkBatchJob?.isActive == true && candidateIds.all { it in runningCandidateIds }) {
                    continue
                }
                artworkBatchJob?.cancelAndJoin()
                artworkBatchJob = null
                runningCandidateIds = candidateIds
                hasRunOnce = true
                artworkBatchJob = launch {
                    try {
                        StationArtworkStore.preload(
                            context = context,
                            stations = candidates,
                            pruneUnused = false
                        ) { station ->
                            currentCoroutineContext().ensureActive()
                            val looper = playerLooperProvider()
                            if (!isStopped() && looper != null) {
                                withContext(Handler(looper).asCoroutineDispatcher()) {
                                    currentCoroutineContext().ensureActive()
                                    if (
                                        !isStopped() &&
                                        catalogProvider()?.findById(station.channelId) != null
                                    ) {
                                        onStationArtworkReady(station)
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(logTag, "Station artwork preparation failed.", failure)
                    } finally {
                        if (runningCandidateIds === candidateIds) {
                            runningCandidateIds = emptySet()
                        }
                    }
                }
            }
        }
    }

    fun request() {
        if (!isStopped()) artworkRequests?.trySend(Unit)
    }

    fun rememberPage(
        browser: MediaSession.ControllerInfo,
        parentId: String,
        items: List<MediaItem>
    ) {
        val ids = LinkedHashSet<String>()
        for (item in items) {
            stationForMediaId(item.mediaId)?.let { ids.add(it.channelId) }
            if (ids.size == batchSize) break
        }

        if (ids.isEmpty()) {
            if (visibleArtworkPages.remove(browser) != null) request()
            return
        }

        val page = VisibleArtworkPage(parentId, ids.toList())
        if (visibleArtworkPages[browser] == page) return
        visibleArtworkPages.remove(browser)
        visibleArtworkPages[browser] = page
        request()
    }

    fun forgetPage(
        browser: MediaSession.ControllerInfo,
        parentId: String?
    ) {
        val existing = visibleArtworkPages[browser] ?: return
        if (parentId == null || existing.parentId == parentId) {
            visibleArtworkPages.remove(browser)
            request()
        }
    }

    fun stop() {
        artworkRequests?.close()
        artworkRequests = null
        artworkBatchJob?.cancel()
        artworkBatchJob = null
        artworkObservationJob?.cancel()
        artworkObservationJob = null
        visibleArtworkPages.clear()
    }

    private fun candidates(): List<RadioStation> {
        if (!libraryDependenciesAvailable()) return emptyList()
        val stationCatalog = catalogProvider() ?: return emptyList()
        val candidates = LinkedHashMap<String, RadioStation>()

        fun add(station: RadioStation?) {
            if (station != null && candidates.size < batchSize) {
                candidates.putIfAbsent(station.channelId, station)
            }
        }

        add(currentStationProvider())
        for (page in visibleArtworkPages.values.toList().asReversed()) {
            for (channelId in page.channelIds) {
                add(validStation(stationCatalog.findById(channelId)))
                if (candidates.size == batchSize) return candidates.values.toList()
            }
        }
        for (station in activeCollectionMembers()) {
            add(station)
            if (candidates.size == batchSize) break
        }
        if (candidates.size < batchSize) {
            for (station in stationCatalog.all()) {
                add(station)
                if (candidates.size == batchSize) break
            }
        }
        return candidates.values.toList()
    }
}
