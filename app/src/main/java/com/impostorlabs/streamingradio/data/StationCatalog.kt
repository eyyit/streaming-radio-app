/*
 * Copyright Impostor Labs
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

package com.impostorlabs.streamingradio.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.AtomicFile
import androidx.annotation.VisibleForTesting
import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.LivePlaybackHub
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.ArrayList
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class StationCatalog internal constructor(
    context: Context,
    private val customFetcher: (suspend (String) -> String)? = null
) : AutoCloseable {

    private data class CatalogState(
        val sources: List<PlaylistSource> = emptyList(),
        val contents: Map<String, List<RadioStation>> = emptyMap(),
        val favorites: List<RadioStation> = emptyList(),
        val exclusions: List<StationExclusion> = emptyList(),
        val allOrder: List<String> = emptyList(),
        val identities: Map<String, String> = emptyMap(),
        val retained: List<RadioStation> = emptyList(),
        val generations: Map<String, Any> = emptyMap(),
        val byChannelId: Map<String, RadioStation> = emptyMap()
    )

    private data class Metadata(
        val sources: String,
        val favorites: String,
        val exclusions: String,
        val allOrder: String,
        val identities: String,
        val retained: String
    )

    private data class Download(
        val body: String,
        val stations: List<RadioStation>
    )

    private data class CacheReplacement(
        val address: String,
        val body: String
    )

    private data class RefreshSource(
        val source: PlaylistSource,
        val generation: Any
    )

    private val applicationContext = context.applicationContext
    private val preferences = AppPreferences(applicationContext)
    private val cookieStore = PlaylistCookieStore(applicationContext)
    private val libraryPreferences = applicationContext.getSharedPreferences(
        "playlist_library",
        Context.MODE_PRIVATE
    )
    private val cacheDirectory = File(applicationContext.filesDir, "playlists")

    private val mutationLock = Any()
    private val closeLock = Any()
    private val refreshMutex = Mutex()
    private val refreshAttempts = LinkedHashMap<String, Long>()

    private val persistenceExecutor =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "StationCatalog-persistence").apply {
                isDaemon = true
            }
        }

    private val persistenceDispatcher: ExecutorCoroutineDispatcher =
        persistenceExecutor.asCoroutineDispatcher()

    private val observerJob = SupervisorJob()
    private val observerScope = CoroutineScope(
        observerJob + persistenceDispatcher
    )

    private val mutableRevisions = MutableStateFlow(0L)

    val revisions: StateFlow<Long> = mutableRevisions.asStateFlow()

    @Volatile
    var lastRefreshFailureCount: Int = 0

    @Volatile
    private var state = CatalogState()

    @Volatile
    private var observingPreferences = false

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            enqueuePreferenceChange(key)
        }

    init {
        val savedValues = libraryPreferences.all
        val legacyMigrated = savedValues[KEY_LEGACY_CATALOG_MIGRATED] == true
        val hasLegacyKeys = !legacyMigrated && (
            savedValues.containsKey(KEY_LEGACY_IDENTITIES) ||
                savedValues.containsKey(KEY_LEGACY_EXCLUSIONS) ||
                savedValues.containsKey(KEY_LEGACY_SNAPSHOTS) ||
                savedValues.containsKey(KEY_LEGACY_FAVORITE_ORDER) ||
                savedValues.containsKey(KEY_LEGACY_ALL_ORDER_CUSTOM) ||
                (savedValues[KEY_ALL_ORDER] as? String)?.let {
                    it.isNotBlank() && !it.trimStart().startsWith("[")
                } == true
            )
        val rawSavedState = readSavedState(savedValues, preferLegacyIdentities = hasLegacyKeys)
        val hasExplicitAllOrder = savedValues[KEY_ALL_ORDER_EXPLICIT] == true ||
            (hasLegacyKeys && savedValues[KEY_LEGACY_ALL_ORDER_CUSTOM] == true)
        val hasExplicitStarredOrder = savedValues[KEY_STARRED_ORDER_EXPLICIT] == true
        val savedState = if (!hasExplicitAllOrder && rawSavedState.allOrder.isNotEmpty()) {
            rawSavedState.copy(allOrder = emptyList())
        } else {
            rawSavedState
        }
        val clearedStaleAllOrder = !hasExplicitAllOrder && rawSavedState.allOrder.isNotEmpty()
        if (!hasExplicitStarredOrder && preferences.presetOrder.isNotEmpty()) {
            preferences.presetOrder = emptyList()
        }
        if (hasLegacyKeys || clearedStaleAllOrder) {
            runCatching {
                writeMetadata(encodeMetadata(savedState))
                libraryPreferences.edit().apply {
                    if (hasLegacyKeys) putBoolean(KEY_LEGACY_CATALOG_MIGRATED, true)
                    if (hasExplicitAllOrder) putBoolean(KEY_ALL_ORDER_EXPLICIT, true)
                }.commit()
            }
        }
        val initialSources = if (libraryPreferences.contains(KEY_SOURCES)) {
            savedState.sources
        } else {
            try {
                PlaylistLibrary.reconcileRemoteUrls(
                    emptyList(),
                    preferences.remotePlaylistLinks
                )
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
        }

        state = savedState
        reloadPlaylistCache(initialSources)

        observingPreferences = true
        preferences.observeChanges(preferenceListener)
        synchronized(singletonLock) {
            liveInstances += this
        }
    }

    fun playlists(): List<PlaylistSource> {
        val snapshot = state
        return snapshot.sources
    }

    fun all(): List<RadioStation> {
        val snapshot = state
        return allRows(snapshot)
    }

    fun starred(): List<RadioStation> {
        val snapshot = state
        return starredRows(snapshot)
    }

    fun history(): List<RadioStation> {
        val snapshot = state
        return historyRows(snapshot)
    }

    fun categories(): List<String> {
        val snapshot = state
        return immutableList(
            allRows(snapshot)
                .map { it.category }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
        )
    }

    fun channelsInCategory(category: String): List<RadioStation> {
        val snapshot = state
        return immutableList(
            allRows(snapshot).filter { it.category == category }
        )
    }

    fun findById(channelId: String): RadioStation? {
        val snapshot = state
        return snapshot.byChannelId[channelId]
    }

    fun findByMediaId(mediaId: String): RadioStation? {
        val snapshot = state
        val channelId = RadioStation.parseChannelId(mediaId) ?: return null
        return snapshot.byChannelId[channelId]
    }

    fun findByMediaIds(mediaIds: List<String>): List<RadioStation> {
        val available = state.byChannelId
        return immutableList(
            mediaIds.mapNotNull { mediaId ->
                RadioStation.parseChannelId(mediaId)?.let(available::get)
            }
        )
    }

    fun search(query: String): List<RadioStation> {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return emptyList()
        val rows = all()
        val exact = ArrayList<RadioStation>()
        val prefix = ArrayList<RadioStation>()
        val containsTitle = ArrayList<RadioStation>()
        val containsCategory = ArrayList<RadioStation>()
        for (station in rows) {
            val title = station.title.lowercase(Locale.ROOT)
            val category = station.category.lowercase(Locale.ROOT)
            when {
                title == needle -> exact += station
                title.startsWith(needle) -> prefix += station
                title.contains(needle) -> containsTitle += station
                category.contains(needle) -> containsCategory += station
            }
        }
        return immutableList(exact + prefix + containsTitle + containsCategory)
    }

    fun sourceStations(sourceId: String): List<RadioStation> {
        val snapshot = state
        val source = snapshot.sources.firstOrNull { it.id == sourceId }
            ?: return emptyList()
        return visibleCorrected(
            snapshot.contents[source.url].orEmpty(),
            snapshot.exclusions,
            all = false
        )
    }

    fun saveLocalPlaylist(name: String, body: String): PlaylistSource =
        synchronized(mutationLock) {
            saveLocalPlaylistLocked(name, body)
        }

    suspend fun saveLocalPlaylistAsync(
        name: String,
        body: String
    ): PlaylistSource = persist {
        saveLocalPlaylistLocked(name, body)
    }

    fun hasStream(streamUri: String): Boolean {
        val normalized = httpUrlOrNull(streamUri) ?: streamUri.trim()
        if (normalized.isEmpty()) return false
        return all().any { it.streamUri.equals(normalized, ignoreCase = false) }
    }

    fun hasStreamInSource(sourceId: String, streamUri: String): Boolean {
        val normalized = httpUrlOrNull(streamUri) ?: streamUri.trim()
        if (normalized.isEmpty()) return false
        return sourceStations(sourceId).any { it.streamUri.equals(normalized, ignoreCase = false) }
    }

    fun addDirectoryStation(
        station: DirectoryLookupClient.DirectoryStation
    ): PlaylistSource = synchronized(mutationLock) {
        addDirectoryStationToPlaylistLocked(station, targetSourceId = null, newPlaylistName = null)
    }

    suspend fun addDirectoryStationAsync(
        station: DirectoryLookupClient.DirectoryStation
    ): PlaylistSource = persist {
        addDirectoryStationToPlaylistLocked(station, targetSourceId = null, newPlaylistName = null)
    }

    fun addDirectoryStationToPlaylist(
        station: DirectoryLookupClient.DirectoryStation,
        targetSourceId: String? = null,
        newPlaylistName: String? = null
    ): PlaylistSource = synchronized(mutationLock) {
        addDirectoryStationToPlaylistLocked(station, targetSourceId, newPlaylistName)
    }

    suspend fun addDirectoryStationToPlaylistAsync(
        station: DirectoryLookupClient.DirectoryStation,
        targetSourceId: String? = null,
        newPlaylistName: String? = null
    ): PlaylistSource = persist {
        addDirectoryStationToPlaylistLocked(station, targetSourceId, newPlaylistName)
    }

    fun removeDirectoryStation(streamUri: String): Boolean =
        synchronized(mutationLock) {
            removeDirectoryStationFromPlaylistLocked(streamUri, sourceId = null)
        }

    suspend fun removeDirectoryStationAsync(streamUri: String): Boolean = persist {
        removeDirectoryStationFromPlaylistLocked(streamUri, sourceId = null)
    }

    fun removeDirectoryStationFromPlaylist(
        streamUri: String,
        sourceId: String
    ): Boolean = synchronized(mutationLock) {
        removeDirectoryStationFromPlaylistLocked(streamUri, sourceId = sourceId)
    }

    suspend fun removeDirectoryStationFromPlaylistAsync(
        streamUri: String,
        sourceId: String
    ): Boolean = persist {
        removeDirectoryStationFromPlaylistLocked(streamUri, sourceId = sourceId)
    }

    fun reorderLocalPlaylist(
        sourceId: String,
        orderedStreamUris: List<String>
    ): Boolean = synchronized(mutationLock) {
        reorderLocalPlaylistLocked(sourceId, orderedStreamUris)
    }

    suspend fun reorderLocalPlaylistAsync(
        sourceId: String,
        orderedStreamUris: List<String>
    ): Boolean = persist {
        reorderLocalPlaylistLocked(sourceId, orderedStreamUris)
    }

    fun moveStationToLocalPlaylist(
        station: RadioStation,
        fromSourceId: String,
        targetSourceId: String? = null,
        newPlaylistName: String? = null,
        copyOnly: Boolean = false
    ): PlaylistSource = synchronized(mutationLock) {
        moveStationToLocalPlaylistLocked(station, fromSourceId, targetSourceId, newPlaylistName, copyOnly)
    }

    suspend fun moveStationToLocalPlaylistAsync(
        station: RadioStation,
        fromSourceId: String,
        targetSourceId: String? = null,
        newPlaylistName: String? = null,
        copyOnly: Boolean = false
    ): PlaylistSource = persist {
        moveStationToLocalPlaylistLocked(station, fromSourceId, targetSourceId, newPlaylistName, copyOnly)
    }

    private fun moveStationToLocalPlaylistLocked(
        station: RadioStation,
        fromSourceId: String,
        targetSourceId: String?,
        newPlaylistName: String?,
        copyOnly: Boolean
    ): PlaylistSource {
        val previous = state
        val trimmedNewName = newPlaylistName?.trim().orEmpty()
        val existingTarget = when {
            !targetSourceId.isNullOrBlank() ->
                previous.sources.firstOrNull { it.id == targetSourceId && it.isLocal }
                    ?: throw IllegalArgumentException("Selected playlist is unavailable.")
            trimmedNewName.isNotEmpty() ->
                previous.sources.firstOrNull {
                    it.isLocal && it.name.equals(trimmedNewName, ignoreCase = true)
                }
            else ->
                previous.sources.firstOrNull { it.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL }
        }
        if (existingTarget != null && existingTarget.id == fromSourceId) {
            return existingTarget
        }

        val address = existingTarget?.url ?: if (trimmedNewName.isNotEmpty()) {
            "local:imported:${UUID.randomUUID()}"
        } else {
            PlaylistLibrary.DIRECTORY_COLLECTION_URL
        }
        val existingStations = existingTarget
            ?.let { previous.contents[it.url].orEmpty() }
            .orEmpty()
        val updatedStations = if (existingStations.any { it.streamUri == station.streamUri }) {
            existingStations
        } else {
            existingStations + station
        }
        val body = PlaylistM3uCodec.format(updatedStations)
        val parsed = parseBody(body, address)
        val targetSource = existingTarget?.copy(stationCount = parsed.size)
            ?: if (trimmedNewName.isNotEmpty()) {
                PlaylistSource(
                    id = "pl_${UUID.randomUUID()}",
                    url = address,
                    name = localName(trimmedNewName),
                    stationCount = parsed.size
                )
            } else {
                PlaylistSource(
                    id = PlaylistLibrary.DIRECTORY_COLLECTION_ID,
                    url = address,
                    name = PlaylistLibrary.DIRECTORY_COLLECTION_NAME,
                    stationCount = parsed.size
                )
            }
        val installed = installLocked(
            source = targetSource,
            downloaded = Download(body, parsed),
            replacingId = existingTarget?.id
        )
        if (!copyOnly) {
            val fromSource = state.sources.firstOrNull { it.id == fromSourceId }
            if (fromSource != null && fromSource.isLocal) {
                removeDirectoryStationFromPlaylistLocked(station.streamUri, sourceId = fromSourceId)
            }
        }
        return installed
    }

    private fun reorderLocalPlaylistLocked(
        sourceId: String,
        orderedStreamUris: List<String>
    ): Boolean {
        val previous = state
        val existingSource = previous.sources.firstOrNull { it.id == sourceId && it.isLocal }
            ?: return false
        val address = existingSource.url
        val existingStations = previous.contents[address].orEmpty()
        if (existingStations.size <= 1) return false

        val byUri = LinkedHashMap<String, RadioStation>(existingStations.size)
        for (station in existingStations) {
            byUri.putIfAbsent(station.streamUri, station)
        }
        val reordered = ArrayList<RadioStation>(existingStations.size)
        val used = HashSet<String>(existingStations.size)
        for (rawUri in orderedStreamUris) {
            val normalized = httpUrlOrNull(rawUri) ?: rawUri.trim()
            val match = byUri[normalized] ?: byUri[rawUri]
            if (match != null && used.add(match.streamUri)) {
                reordered.add(match)
            }
        }
        for (station in existingStations) {
            if (used.add(station.streamUri)) {
                reordered.add(station)
            }
        }
        if (reordered.map { it.streamUri } == existingStations.map { it.streamUri }) {
            return false
        }
        val body = PlaylistM3uCodec.format(reordered)
        val parsed = parseBody(body, address)
        installLocked(
            source = existingSource.copy(stationCount = parsed.size),
            downloaded = Download(body, parsed),
            replacingId = existingSource.id
        )
        return true
    }

    private fun addDirectoryStationToPlaylistLocked(
        entry: DirectoryLookupClient.DirectoryStation,
        targetSourceId: String?,
        newPlaylistName: String?
    ): PlaylistSource {
        val previous = state
        val trimmedNewName = newPlaylistName?.trim().orEmpty()
        val existingSource = when {
            !targetSourceId.isNullOrBlank() ->
                previous.sources.firstOrNull { it.id == targetSourceId && it.isLocal }
                    ?: throw IllegalArgumentException("Selected playlist is unavailable.")
            trimmedNewName.isNotEmpty() ->
                previous.sources.firstOrNull {
                    it.isLocal && it.name.equals(trimmedNewName, ignoreCase = true)
                }
            else ->
                previous.sources.firstOrNull { it.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL }
        }

        val address = existingSource?.url ?: if (trimmedNewName.isNotEmpty()) {
            "local:imported:${UUID.randomUUID()}"
        } else {
            PlaylistLibrary.DIRECTORY_COLLECTION_URL
        }
        val existingStations = existingSource
            ?.let { previous.contents[it.url].orEmpty() }
            .orEmpty()

        val radioStation = entry.toRadioStation()
        val updatedStations = if (existingStations.any { it.streamUri == radioStation.streamUri }) {
            existingStations
        } else {
            existingStations + radioStation
        }

        val body = PlaylistM3uCodec.format(updatedStations)
        val parsed = parseBody(body, address)
        val targetSource = existingSource?.copy(stationCount = parsed.size)
            ?: if (trimmedNewName.isNotEmpty()) {
                PlaylistSource(
                    id = "pl_${UUID.randomUUID()}",
                    url = address,
                    name = localName(trimmedNewName),
                    stationCount = parsed.size
                )
            } else {
                PlaylistSource(
                    id = PlaylistLibrary.DIRECTORY_COLLECTION_ID,
                    url = address,
                    name = PlaylistLibrary.DIRECTORY_COLLECTION_NAME,
                    stationCount = parsed.size
                )
            }

        val installed = installLocked(
            source = targetSource,
            downloaded = Download(body, parsed),
            replacingId = existingSource?.id
        )

        // If the station was previously hidden or removed, restore its visibility.
        val current = state
        val remainingExclusions = current.exclusions.filterNot {
            it.station.streamUri == radioStation.streamUri
        }
        if (remainingExclusions.size != current.exclusions.size) {
            publishLocked(current.copy(exclusions = remainingExclusions))
        }
        return installed
    }

    private fun removeDirectoryStationFromPlaylistLocked(
        streamUri: String,
        sourceId: String?
    ): Boolean {
        val normalized = httpUrlOrNull(streamUri) ?: streamUri.trim()
        val previous = state
        val existingSource = if (!sourceId.isNullOrBlank()) {
            previous.sources.firstOrNull { it.id == sourceId && it.isLocal }
        } else {
            previous.sources.firstOrNull { it.url == PlaylistLibrary.DIRECTORY_COLLECTION_URL }
        } ?: return false
        val address = existingSource.url
        val existingStations = previous.contents[address].orEmpty()
        val remaining = existingStations.filterNot { it.streamUri == normalized }
        if (remaining.size == existingStations.size) {
            return false
        }
        if (remaining.isEmpty()) {
            return removePlaylist(existingSource.id)
        }
        val body = PlaylistM3uCodec.format(remaining)
        val parsed = parseBody(body, address)
        installLocked(
            source = existingSource.copy(stationCount = parsed.size),
            downloaded = Download(body, parsed),
            replacingId = existingSource.id
        )
        return true
    }

    fun renameLocalPlaylist(name: String, sourceId: String): Boolean =
        synchronized(mutationLock) {
            val previous = state
            val index = previous.sources.indexOfFirst { it.id == sourceId }
            if (index < 0) {
                return@synchronized false
            }

            val source = previous.sources[index]
            if (!source.isLocal) {
                return@synchronized false
            }

            val normalizedName = localName(name)
            if (source.name == normalizedName) {
                return@synchronized true
            }

            val sources = previous.sources.toMutableList()
            sources[index] = source.copy(name = normalizedName)
            publishLocked(previous.copy(sources = sources))
            true
        }

    suspend fun validatePlaylist(url: String): List<RadioStation> {
        val address = remoteAddress(url)
        return download(address).stations
    }

    suspend fun savePlaylist(
        name: String,
        url: String,
        editingId: String? = null
    ): PlaylistSource {
        val address = remoteAddress(url)
        val normalizedName = name.trim().ifBlank {
            PlaylistNames.fromUrl(address, "Playlist")
        }
        CatalogLimits.field(
            normalizedName,
            CatalogLimits.MAX_NAME,
            "Playlist name"
        )

        val downloaded = download(address)
        currentCoroutineContext().ensureActive()

        return persist {
            val previous = state
            val editedSource = if (editingId == null) {
                null
            } else {
                previous.sources.firstOrNull { it.id == editingId }
                    ?: throw IllegalArgumentException(
                        "The playlist was removed while it was being downloaded"
                    )
            }

            if (editedSource?.isLocal == true) {
                throw IllegalArgumentException(
                    "A local playlist cannot be edited as a remote playlist"
                )
            }

            val descriptor = PlaylistSource(
                id = editedSource?.id ?: "pl_${UUID.randomUUID()}",
                url = address,
                name = normalizedName,
                stationCount = downloaded.stations.size
            )

            installLocked(
                source = descriptor,
                downloaded = downloaded,
                replacingId = editedSource?.id
            )
        }
    }

    fun replaceRemotePlaylists(urls: List<String>): Unit =
        synchronized(mutationLock) {
            replaceRemotePlaylistsLocked(urls)
        }

    fun removePlaylist(sourceId: String): Boolean =
        synchronized(mutationLock) {
            val previous = state
            if (previous.sources.none { it.id == sourceId }) {
                return@synchronized false
            }

            val sources = previous.sources.filterNot { it.id == sourceId }
            val addresses = sources.mapTo(LinkedHashSet()) { it.url }
            val proposed = previous.copy(
                sources = sources,
                contents = previous.contents.filterKeys { it in addresses }
            )

            publishLocked(proposed)
            synchronizeRemoteLinksLocked()
            deleteUnusedCaches(previous.sources, state.sources)
            true
        }

    suspend fun refreshPlaylists(force: Boolean = false): Int =
        refreshMutex.withLock {
            var accepted = 0
            var failures = 0

            try {
                currentCoroutineContext().ensureActive()
                val captured = state
                val sources = PlaylistLibrary.remoteSources(captured.sources)
                    .map { source ->
                        RefreshSource(
                            source = source,
                            generation = captured.generations.getValue(source.id)
                        )
                    }

                for (request in sources) {
                    currentCoroutineContext().ensureActive()

                    try {
                        val shouldDownload = persist {
                            if (!isCurrentRefresh(state, request)) {
                                false
                            } else {
                                val address = request.source.url
                                val now = SystemClock.elapsedRealtime()
                                val lastAttempt = refreshAttempts[address]
                                val elapsed = if (lastAttempt == null) {
                                    null
                                } else {
                                    now - lastAttempt
                                }

                                if (
                                    !force &&
                                    elapsed != null &&
                                    elapsed >= 0L &&
                                    elapsed < REFRESH_INTERVAL_MS
                                ) {
                                    false
                                } else {
                                    refreshAttempts[address] = now
                                    true
                                }
                            }
                        }

                        if (!shouldDownload) {
                            continue
                        }

                        val address = remoteAddress(request.source.url)
                        val downloaded = download(address)
                        currentCoroutineContext().ensureActive()

                        val installed = persist {
                            val latest = state
                            if (!isCurrentRefresh(latest, request)) {
                                false
                            } else {
                                val source = latest.sources.first {
                                    it.id == request.source.id
                                }
                                installLocked(
                                    source = source.copy(
                                        stationCount = downloaded.stations.size
                                    ),
                                    downloaded = downloaded,
                                    replacingId = source.id
                                )
                                true
                            }
                        }

                        if (installed) {
                            accepted += 1
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        synchronized(mutationLock) {
                            refreshAttempts.remove(request.source.url)
                        }
                        failures += 1
                    }
                }

                accepted
            } finally {
                withContext(NonCancellable + persistenceDispatcher) {
                    synchronized(mutationLock) {
                        if (lastRefreshFailureCount != failures) {
                            lastRefreshFailureCount = failures
                            advanceRevisionLocked()
                        }
                    }
                }
            }
        }

    suspend fun syncRemotePlaylists(force: Boolean = false) {
        currentCoroutineContext().ensureActive()
        persist {
            replaceRemotePlaylistsLocked(preferences.remotePlaylistLinks)
        }
        refreshPlaylists(force)
    }

    fun moveStation(
        channelId: String,
        delta: Int,
        starredOnly: Boolean
    ): Boolean = synchronized(mutationLock) {
        if (
            (delta != -1 && delta != 1) ||
            preferences.playMode == QueuePlayMode.MOST_LISTENED
        ) {
            return@synchronized false
        }

        val snapshot = state
        val displayed = if (starredOnly) {
            starredRows(snapshot)
        } else {
            allRows(snapshot)
        }
        val index = displayed.indexOfFirst { it.channelId == channelId }
        if (index < 0) {
            return@synchronized false
        }

        val destination = index + delta
        if (destination !in displayed.indices) {
            return@synchronized false
        }

        val orderedIds = displayed.map { it.channelId }.toMutableList()
        Collections.swap(orderedIds, index, destination)
        val visibleIds = orderedIds.toHashSet()
        val savedOrder = if (starredOnly) {
            preferences.presetOrder
        } else {
            snapshot.allOrder
        }
        val newOrder = (
            orderedIds + savedOrder.filterNot { it in visibleIds }
        ).distinct()

        if (starredOnly) {
            libraryPreferences.edit().putBoolean(KEY_STARRED_ORDER_EXPLICIT, true).apply()
            preferences.presetOrder = newOrder
        } else {
            libraryPreferences.edit().putBoolean(KEY_ALL_ORDER_EXPLICIT, true).apply()
            publishLocked(snapshot.copy(allOrder = newOrder))
        }
        true
    }

    fun hasCustomAllOrder(): Boolean {
        val snapshot = state
        return snapshot.allOrder.isNotEmpty()
    }

    fun resetAllOrder(): Unit = synchronized(mutationLock) {
        val snapshot = state
        libraryPreferences.edit().putBoolean(KEY_ALL_ORDER_EXPLICIT, false).apply()
        if (snapshot.allOrder.isNotEmpty()) {
            publishLocked(snapshot.copy(allOrder = emptyList()))
        }
        Unit
    }

    fun hideFromAll(station: RadioStation): Unit =
        synchronized(mutationLock) {
            val previous = state
            val preserveRemoval = previous.exclusions.any {
                it.removed && matches(it.station, station)
            }
            val rules = StationVisibility.exclude(
                previous.exclusions,
                freezeStation(station),
                removed = preserveRemoval
            )
            publishLocked(previous.copy(exclusions = rules))
            Unit
        }

    fun removeFromApp(station: RadioStation): Unit =
        synchronized(mutationLock) {
            val previous = state
            val supplied = freezeStation(station)
            val affectedIds = (
                members(previous) +
                    previous.favorites +
                    previous.retained +
                    supplied
                )
                .filter { matches(it, supplied) }
                .mapTo(LinkedHashSet()) { it.channelId }

            val rules = StationVisibility.exclude(
                previous.exclusions,
                supplied,
                removed = true
            )

            publishLocked(
                previous.copy(
                    exclusions = rules,
                    favorites = previous.favorites.filterNot {
                        it.channelId in affectedIds
                    }
                )
            )

            val starredIds = preferences.starredIds
            val remainingStars = starredIds.filterNotTo(LinkedHashSet()) {
                it in affectedIds
            }
            if (remainingStars != starredIds) {
                preferences.starredIds = remainingStars
            }

            val historyIds = preferences.historyIds
            val remainingHistory = historyIds.filterNot { it in affectedIds }
            if (remainingHistory != historyIds) {
                preferences.historyIds = remainingHistory
            }
            Unit
        }

    fun restoreStation(streamUrl: String): Boolean =
        synchronized(mutationLock) {
            val previous = state
            if (previous.exclusions.none { it.station.streamUri == streamUrl }) {
                return@synchronized false
            }

            val sourceStreams = members(previous)
                .mapTo(LinkedHashSet()) { it.streamUri }
            if (streamUrl !in sourceStreams) {
                return@synchronized false
            }

            val restored = StationVisibility.restore(
                previous.exclusions,
                streamUrl,
                sourceStreams
            )
            if (restored == previous.exclusions) {
                return@synchronized false
            }

            publishLocked(previous.copy(exclusions = restored))
            true
        }

    fun restoreStation(exclusion: StationExclusion): Boolean =
        restoreStation(exclusion.station.streamUri)

    fun restorableStations(): List<StationExclusion> {
        val snapshot = state
        return immutableList(
            snapshot.exclusions.map { exclusion ->
                exclusion.copy(
                    station = correctStation(exclusion.station)
                )
            }
        )
    }

    fun canRestoreStation(exclusion: StationExclusion): Boolean {
        val snapshot = state
        val stream = exclusion.station.streamUri
        return snapshot.exclusions.any { it.station.streamUri == stream } &&
            members(snapshot).any { it.streamUri == stream }
    }

    fun exclusionSourceNames(exclusion: StationExclusion): List<String> {
        val snapshot = state
        val stream = exclusion.station.streamUri
        return immutableList(
            snapshot.sources
                .filter { source ->
                    snapshot.contents[source.url].orEmpty().any {
                        it.streamUri == stream
                    }
                }
                .map { it.name }
                .distinct()
        )
    }

    fun isDetachedStarred(channelId: String): Boolean {
        val snapshot = state
        val starredIds = preferences.starredIds
        return channelId in starredIds &&
            members(snapshot).none { it.channelId == channelId } &&
            favoriteRows(snapshot, starredIds).any {
                it.channelId == channelId
            }
    }

    fun preferredResumeStation(): RadioStation? {
        val snapshot = state
        return historyRows(snapshot).firstOrNull()
            ?: starredRows(snapshot).firstOrNull()
            ?: allRows(snapshot).firstOrNull()
    }

    @VisibleForTesting
    internal fun reloadPlaylistCache(sources: List<PlaylistSource>): Unit =
        synchronized(mutationLock) {
            val suppliedSources = immutableList(sources)
            CatalogLimits.sources(suppliedSources)
            require(
                suppliedSources.map { it.id }.distinct().size ==
                    suppliedSources.size
            ) {
                "Playlist IDs must be unique"
            }
            require(
                suppliedSources.map { it.url }.distinct().size ==
                    suppliedSources.size
            ) {
                "Playlist URLs must be unique"
            }

            val previous = state
            val contents = LinkedHashMap<String, List<RadioStation>>()
            var identities = LinkedHashMap(previous.identities)
            val hydratedSources = ArrayList<PlaylistSource>()

            for (source in suppliedSources) {
                var admitted: List<RadioStation>? = null

                try {
                    if (!source.isLocal) {
                        remoteAddress(source.url)
                    }
                    val body = readCachedBody(source.url)
                    val parsed = parseBody(body, source.url)
                    CatalogLimits.catalog(
                        contents.values.toList() + listOf(parsed)
                    )
                    val proposedIdentities = LinkedHashMap(identities)
                    admitted = bindIdentities(
                        parsed,
                        proposedIdentities,
                        previous.contents[source.url].orEmpty()
                    )
                    identities = proposedIdentities
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    val lastGood = previous.contents[source.url]
                    if (lastGood != null) {
                        try {
                            CatalogLimits.catalog(
                                contents.values.toList() + listOf(lastGood)
                            )
                            val proposedIdentities = LinkedHashMap(identities)
                            admitted = bindIdentities(
                                lastGood,
                                proposedIdentities
                            )
                            identities = proposedIdentities
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            admitted = null
                        }
                    }
                }

                val rows = admitted.orEmpty()
                contents[source.url] = rows
                hydratedSources += source.copy(stationCount = rows.size)
            }

            publishLocked(
                previous.copy(
                    sources = hydratedSources,
                    contents = contents,
                    identities = identities
                )
            )
            synchronizeRemoteLinksLocked()
            Unit
        }

    private fun saveLocalPlaylistLocked(
        name: String,
        body: String
    ): PlaylistSource {
        val normalizedName = localName(name)
        val token = UUID.randomUUID().toString()
        val address = "local:imported:$token"
        val stations = parseBody(body, address)
        val source = PlaylistSource(
            id = "pl_$token",
            url = address,
            name = normalizedName,
            stationCount = stations.size
        )

        return installLocked(
            source = source,
            downloaded = Download(body, stations),
            replacingId = null
        )
    }

    private fun installLocked(
        source: PlaylistSource,
        downloaded: Download,
        replacingId: String?
    ): PlaylistSource {
        val previous = state
        val sources = previous.sources.toMutableList()

        if (replacingId == null) {
            sources += source
        } else {
            val index = sources.indexOfFirst { it.id == replacingId }
            require(index >= 0) {
                "The playlist no longer exists"
            }
            sources[index] = source
        }

        require(
            sources.none { it.id != source.id && it.url == source.url }
        ) {
            "This playlist URL is already saved"
        }
        CatalogLimits.sources(sources)

        val addresses = sources.mapTo(LinkedHashSet()) { it.url }
        val contents = LinkedHashMap(
            previous.contents.filterKeys { it in addresses }
        )
        contents[source.url] = downloaded.stations
        CatalogLimits.catalog(
            sources.map { contents[it.url].orEmpty() }
        )

        val previousSourceStations = replacingId
            ?.let { id -> previous.sources.firstOrNull { it.id == id } }
            ?.let { previous.contents[it.url].orEmpty() }
            ?: previous.contents[source.url].orEmpty()
        val identities = LinkedHashMap(previous.identities)
        contents[source.url] = bindIdentities(
            downloaded.stations,
            identities,
            previousSourceStations
        )

        publishLocked(
            proposed = previous.copy(
                sources = sources,
                contents = contents,
                identities = identities
            ),
            replacement = CacheReplacement(source.url, downloaded.body)
        )

        synchronizeRemoteLinksLocked()
        deleteUnusedCaches(previous.sources, state.sources)
        return state.sources.first { it.id == source.id }
    }

    private fun replaceRemotePlaylistsLocked(urls: List<String>) {
        val previous = state
        val sources = PlaylistLibrary.reconcileRemoteUrls(
            previous.sources,
            urls
        )

        if (sources == previous.sources) {
            synchronizeRemoteLinksLocked()
            return
        }

        val addresses = sources.mapTo(LinkedHashSet()) { it.url }
        publishLocked(
            previous.copy(
                sources = sources,
                contents = previous.contents.filterKeys { it in addresses }
            )
        )
        synchronizeRemoteLinksLocked()
        deleteUnusedCaches(previous.sources, state.sources)
    }

    private suspend fun download(address: String): Download =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val body = customFetcher?.invoke(address) ?: SafeHttp.getTextWithCookies(
                url = address,
                maxBytes = CatalogLimits.MAX_BYTES,
                userAgent = HTTP_AGENT,
                cookieHeaderProvider = cookieStore::cookieHeaderFor,
                onSetCookies = cookieStore::storeFromHeaders
            )
            currentCoroutineContext().ensureActive()
            val stations = parseBody(body, address)
            currentCoroutineContext().ensureActive()
            Download(body, stations)
        }

    private fun parseBody(
        body: String,
        address: String
    ): List<RadioStation> {
        CatalogLimits.body(body)
        val parsed = PlaylistLibrary.parseCachedPlaylist(body, address)
        require(parsed.size <= CatalogLimits.MAX_STATIONS_PER_SOURCE) {
            "Too many stations in the playlist"
        }
        return freezeStations(parsed)
    }

    private fun remoteAddress(url: String): String {
        val address = url.trim()
        CatalogLimits.field(
            address,
            CatalogLimits.MAX_URL,
            "Playlist URL"
        )
        PlaylistLibrary.requireRemoteUrl(address)
        return address
    }

    private fun localName(name: String): String {
        val normalized = name.trim().ifBlank { "Imported playlist" }
        CatalogLimits.field(
            normalized,
            CatalogLimits.MAX_NAME,
            "Playlist name"
        )
        return normalized
    }

    /**
     * Cancellation can prevent entry into a transaction. Once synchronous work
     * begins, its durable write and any recovery finish before this call exits.
     */
    private suspend fun <T> persist(block: () -> T): T =
        withContext(persistenceDispatcher) {
            val requestingContext = currentCoroutineContext()
            requestingContext.ensureActive()

            withContext(NonCancellable) {
                synchronized(mutationLock) {
                    requestingContext.ensureActive()
                    block()
                }
            }
        }

    private fun publishLocked(
        proposed: CatalogState,
        replacement: CacheReplacement? = null
    ) {
        val previous = state
        val prepared = prepareState(proposed, previous)
        val oldMetadata = encodeMetadata(previous)
        val newMetadata = encodeMetadata(prepared)
        val metadataChanged = oldMetadata != newMetadata

        val originalValues = if (metadataChanged) {
            capturePreferenceValues()
        } else {
            emptyMap()
        }

        val previousBody = if (replacement == null) {
            null
        } else {
            try {
                readCachedBody(replacement.address)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

        var cacheWriteStarted = false
        var metadataWriteStarted = false

        try {
            if (replacement != null) {
                cacheWriteStarted = true
                writeCachedBody(replacement.address, replacement.body)
            }

            if (metadataChanged) {
                metadataWriteStarted = true
                writeMetadata(newMetadata)
            }
        } catch (failure: Throwable) {
            if (metadataWriteStarted) {
                restorePreferenceValues(originalValues, failure)
            }

            if (cacheWriteStarted && replacement != null) {
                try {
                    if (previousBody == null) {
                        cacheFile(replacement.address).delete()
                    } else {
                        writeCachedBody(replacement.address, previousBody)
                    }
                } catch (rollbackFailure: Throwable) {
                    suppress(failure, rollbackFailure)
                }
            }
            throw failure
        }

        state = prepared

        val remoteAddresses = PlaylistLibrary.remoteSources(prepared.sources)
            .mapTo(LinkedHashSet()) { it.url }
        refreshAttempts.keys.retainAll(remoteAddresses)
        advanceRevisionLocked()
    }

    private fun prepareState(
        proposed: CatalogState,
        previous: CatalogState
    ): CatalogState {
        CatalogLimits.sources(proposed.sources)

        val contents = LinkedHashMap<String, List<RadioStation>>()
        val sources = proposed.sources.map { source ->
            val rows = freezeStations(proposed.contents[source.url].orEmpty())
            contents[source.url] = rows
            source.copy(stationCount = rows.size)
        }
        CatalogLimits.catalog(sources.map { contents[it.url].orEmpty() })
        CatalogLimits.sources(sources)

        val exclusions = immutableList(
            proposed.exclusions.map {
                it.copy(station = freezeStation(it.station))
            }
        )
        val base = proposed.copy(
            sources = immutableList(sources),
            contents = immutableMap(contents),
            exclusions = exclusions
        )

        val currentMembers = members(base)
        val currentIds = currentMembers.mapTo(LinkedHashSet()) {
            it.channelId
        }

        val candidates = distinctStations(
            currentMembers +
                members(previous) +
                proposed.favorites +
                previous.favorites +
                proposed.retained +
                previous.retained +
                exclusions.map { it.station }
        )
        val starredIds = preferences.starredIds.toSet()
        val favorites = StationVisibility.visible(
            candidates.filter { it.channelId in starredIds },
            exclusions,
            all = false
        )

        val identities = LinkedHashMap(proposed.identities)
        supplementIdentities(identities, favorites)
        supplementIdentities(identities, exclusions.map { it.station })
        supplementIdentities(identities, proposed.retained)

        val protectedIds = LinkedHashSet<String>()
        protectedIds.addAll(currentIds)
        protectedIds.addAll(starredIds)
        protectedIds.addAll(
            preferences.historyIds.take(AppPreferences.MAX_HISTORY)
        )
        LivePlaybackHub.snapshot().activeChannelId?.let {
            protectedIds += it
        }
        protectedIds.addAll(exclusions.map { it.station.channelId })

        val protectedStreams = LinkedHashSet<String>()
        protectedStreams.addAll(currentMembers.map { it.streamUri })
        protectedStreams.addAll(exclusions.map { it.station.streamUri })

        val optionalAddresses = identities.entries
            .filter { (address, id) ->
                address !in protectedStreams && id !in protectedIds
            }
            .map { it.key }

        val retainedOptional = optionalAddresses
            .takeLast(CatalogLimits.MAX_RETAINED_IDENTITIES)
            .toHashSet()

        val retainedIdentities = LinkedHashMap<String, String>()
        for ((address, id) in identities) {
            if (
                address in protectedStreams ||
                id in protectedIds ||
                address in retainedOptional
            ) {
                retainedIdentities[address] = id
            }
        }

        val retainedIds = retainedIdentities.values.toHashSet()
        val retained = StationVisibility.visible(
            candidates.filter {
                it.channelId !in currentIds && it.channelId in retainedIds
            },
            exclusions,
            all = false
        ).sortedBy { it.channelId }

        val previousSources = previous.sources.associateBy { it.id }
        val generations = LinkedHashMap<String, Any>()
        for (source in sources) {
            val oldSource = previousSources[source.id]
            val oldGeneration = previous.generations[source.id]
            val unchangedMembership =
                oldSource?.url == source.url &&
                    previous.contents[source.url].orEmpty() ==
                    contents[source.url].orEmpty()

            generations[source.id] = if (
                oldGeneration != null && unchangedMembership
            ) {
                oldGeneration
            } else {
                Any()
            }
        }

        return withLookupIndex(CatalogState(
            sources = immutableList(sources),
            contents = immutableMap(contents),
            favorites = freezeStations(favorites),
            exclusions = exclusions,
            allOrder = immutableList(
                proposed.allOrder
                    .filter { it in retainedIds }
                    .distinct()
            ),
            identities = immutableMap(retainedIdentities),
            retained = freezeStations(retained),
            generations = immutableMap(generations)
        ))
    }

    private fun bindIdentities(
        stations: List<RadioStation>,
        identities: LinkedHashMap<String, String>,
        previousSourceStations: List<RadioStation> = emptyList()
    ): List<RadioStation> {
        val reserved = identities.values.toHashSet()
        val claimedInBatch = HashSet<String>(stations.size)
        val newBaseCounts = HashMap<String, Int>(stations.size)
        for (station in stations) {
            identities[station.streamUri]?.let(claimedInBatch::add)
            canonicalBaseUrl(station.streamUri)?.let { base ->
                newBaseCounts[base] = (newBaseCounts[base] ?: 0) + 1
            }
        }

        val oldBaseCounts = HashMap<String, Int>(previousSourceStations.size)
        val oldByBase = HashMap<String, RadioStation>(previousSourceStations.size)
        for (oldStation in previousSourceStations) {
            val base = canonicalBaseUrl(oldStation.streamUri) ?: continue
            val count = (oldBaseCounts[base] ?: 0) + 1
            oldBaseCounts[base] = count
            if (count == 1) {
                oldByBase[base] = oldStation
            } else {
                oldByBase.remove(base)
            }
        }

        val identitiesByBase = if (previousSourceStations.isEmpty()) {
            val grouped = HashMap<String, MutableList<Pair<String, String>>>()
            for ((address, id) in identities) {
                val base = canonicalBaseUrl(address) ?: continue
                grouped.getOrPut(base) { mutableListOf() }.add(address to id)
            }
            grouped
        } else {
            emptyMap()
        }

        val bound = ArrayList<RadioStation>(stations.size)

        for (station in stations) {
            val registered = identities[station.streamUri]
            val id = if (registered != null) {
                claimedInBatch += registered
                registered
            } else {
                val matchedId = reuseTokenRotatedIdentity(
                    station = station,
                    identities = identities,
                    newBaseCounts = newBaseCounts,
                    oldByBase = oldByBase,
                    identitiesByBase = identitiesByBase,
                    claimedInBatch = claimedInBatch,
                    reserved = reserved
                )
                if (matchedId != null) {
                    matchedId
                } else {
                    var candidate = station.channelId
                    if (candidate.isBlank() || candidate in reserved) {
                        candidate = "stream_${PlaylistM3uCodec.stableKey(station.streamUri)}"
                        var suffix = 1L
                        while (candidate in reserved) {
                            candidate = "stream_${
                                PlaylistM3uCodec.stableKey(
                                    "${station.streamUri}:$suffix"
                                )
                            }"
                            suffix += 1L
                        }
                    }
                    identities[station.streamUri] = candidate
                    reserved += candidate
                    claimedInBatch += candidate
                    candidate
                }
            }

            bound += freezeStation(station.copy(channelId = id))
        }

        return immutableList(bound)
    }

    private fun reuseTokenRotatedIdentity(
        station: RadioStation,
        identities: LinkedHashMap<String, String>,
        newBaseCounts: Map<String, Int>,
        oldByBase: Map<String, RadioStation>,
        identitiesByBase: Map<String, List<Pair<String, String>>>,
        claimedInBatch: MutableSet<String>,
        reserved: MutableSet<String>
    ): String? {
        val base = canonicalBaseUrl(station.streamUri) ?: return null
        if (newBaseCounts[base] != 1) return null

        val oldStation = oldByBase[base]
        val reusedId: String? = when {
            oldStation != null &&
                oldStation.streamUri != station.streamUri &&
                (oldStation.streamUri.contains('?') || station.streamUri.contains('?')) &&
                oldStation.channelId !in claimedInBatch -> oldStation.channelId
            oldStation == null && identitiesByBase.isNotEmpty() -> {
                val matches = identitiesByBase[base].orEmpty()
                val distinctIds = matches.map { it.second }.distinct()
                val candidateId = distinctIds.singleOrNull()
                if (
                    candidateId != null &&
                    candidateId !in claimedInBatch &&
                    matches.any { (addr, _) ->
                        addr != station.streamUri &&
                            (addr.contains('?') || station.streamUri.contains('?'))
                    }
                ) {
                    candidateId
                } else {
                    null
                }
            }
            else -> null
        }
        if (reusedId == null || reusedId.isBlank()) return null

        // Keep identities a 1-to-1 bijection so decodeIdentities() preserves every entry across restarts.
        val iterator = identities.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value == reusedId) {
                iterator.remove()
            }
        }
        identities[station.streamUri] = reusedId
        reserved += reusedId
        claimedInBatch += reusedId
        return reusedId
    }

    private fun canonicalBaseUrl(streamUri: String): String? {
        val parsed = try {
            java.net.URI(streamUri)
        } catch (_: Exception) {
            return null
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = parsed.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        val port = parsed.port
        val effectivePort = when {
            port == -1 -> ""
            scheme == "https" && port == 443 -> ""
            scheme == "http" && port == 80 -> ""
            else -> ":$port"
        }
        val path = parsed.rawPath.orEmpty()
        return "$scheme://$host$effectivePort$path"
    }

    private fun supplementIdentities(
        identities: LinkedHashMap<String, String>,
        stations: List<RadioStation>
    ) {
        val reserved = identities.values.toHashSet()
        for (station in stations) {
            val address = station.streamUri
            val id = station.channelId
            if (
                address !in identities &&
                httpUrlOrNull(address) != null &&
                id.isNotBlank() &&
                id.length <= CatalogLimits.MAX_ID &&
                id !in reserved
            ) {
                identities[address] = id
                reserved += id
            }
        }
    }

    private fun isCurrentRefresh(
        snapshot: CatalogState,
        request: RefreshSource
    ): Boolean {
        val source = snapshot.sources.firstOrNull {
            it.id == request.source.id
        } ?: return false

        return source.url == request.source.url &&
            snapshot.generations[source.id] === request.generation
    }

    private fun synchronizeRemoteLinksLocked() {
        val addresses = PlaylistLibrary.remoteSources(state.sources)
            .map { it.url }
        if (preferences.remotePlaylistLinks != addresses) {
            preferences.remotePlaylistLinks = addresses
        }
    }

    private fun enqueuePreferenceChange(key: String?) {
        if (!observingPreferences) {
            return
        }

        observerScope.launch {
            try {
                synchronized(mutationLock) {
                    if (observingPreferences) {
                        if (key == AppPreferences.KEY_STARRED || key == null) {
                            publishLocked(state)
                        } else {
                            advanceRevisionLocked()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed observer transaction leaves the committed state intact.
                // Browse projections continue to read the live preferences.
            }
        }
    }

    private fun advanceRevisionLocked() {
        mutableRevisions.value = mutableRevisions.value + 1L
    }

    /**
     * Waits for observer transactions already submitted to the serial executor.
     * Tests must first deliver any pending main-looper preference callbacks.
     */
    @VisibleForTesting
    internal suspend fun awaitPreferenceChangesForTest() {
        withContext(persistenceDispatcher) {
            Unit
        }
    }

    @VisibleForTesting
    internal val observationStoppedForTest: Boolean
        get() = observerJob.isCompleted && persistenceExecutor.isShutdown

    /**
     * Releases this catalog's preference listener and worker. Call after its
     * callers have finished using it, from outside its persistence worker.
     * Joining outside mutationLock lets an in-progress transaction finish.
     */
    override fun close() {
        synchronized(closeLock) {
            if (persistenceExecutor.isShutdown) return

            observingPreferences = false
            try {
                preferences.stopObservingChanges(preferenceListener)
            } finally {
                try {
                    runBlocking {
                        observerJob.cancelAndJoin()
                    }
                } finally {
                    persistenceDispatcher.close()
                    synchronized(singletonLock) {
                        liveInstances.remove(this)
                        if (sharedInstance === this) {
                            sharedInstance = null
                        }
                    }
                }
            }
        }
    }

    private fun members(snapshot: CatalogState): List<RadioStation> {
        val byId = LinkedHashMap<String, RadioStation>()
        for (source in snapshot.sources) {
            for (station in snapshot.contents[source.url].orEmpty()) {
                if (station.channelId !in byId) {
                    byId[station.channelId] = station
                }
            }
        }
        return byId.values.toList()
    }

    private fun allRows(snapshot: CatalogState): List<RadioStation> {
        val visible = StationVisibility.visible(
            members(snapshot),
            snapshot.exclusions,
            all = true
        )
        val ordered = projectOrder(visible, snapshot.allOrder)
        return correctStations(applyListeningOrder(ordered))
    }

    private fun favoriteRows(
        snapshot: CatalogState,
        starredIds: Set<String>
    ): List<RadioStation> {
        val selected = distinctStations(
            members(snapshot).filter { it.channelId in starredIds } +
                snapshot.favorites.filter { it.channelId in starredIds } +
                snapshot.retained.filter { it.channelId in starredIds }
        )
        return StationVisibility.visible(
            selected,
            snapshot.exclusions,
            all = false
        )
    }

    private fun starredRows(snapshot: CatalogState): List<RadioStation> {
        val selected = favoriteRows(snapshot, preferences.starredIds)
        val ordered = projectOrder(selected, preferences.presetOrder)
        return correctStations(applyListeningOrder(ordered))
    }

    /**
     * Built before publication, including preference-observer publications.
     * Media IDs share this index after their scope/artwork decorations are parsed.
     */
    private fun withLookupIndex(
        snapshot: CatalogState
    ): CatalogState {
        val starredIds = preferences.starredIds
        val candidates = distinctStations(
            members(snapshot) +
                snapshot.favorites.filter { it.channelId in starredIds } +
                snapshot.retained
        )
        val byChannelId = visibleCorrected(
            candidates,
            snapshot.exclusions,
            all = false
        ).associateBy { it.channelId }
        return snapshot.copy(byChannelId = immutableMap(byChannelId))
    }

    private fun historyRows(snapshot: CatalogState): List<RadioStation> {
        val historyIds = preferences.historyIds
            .take(AppPreferences.MAX_HISTORY)
        val available = snapshot.byChannelId
        return immutableList(
            historyIds.distinct().mapNotNull(available::get)
        )
    }

    private fun projectOrder(
        stations: List<RadioStation>,
        order: List<String>
    ): List<RadioStation> {
        val remaining = LinkedHashMap<String, RadioStation>()
        for (station in stations) {
            if (station.channelId !in remaining) {
                remaining[station.channelId] = station
            }
        }

        val result = ArrayList<RadioStation>(remaining.size)
        for (id in order) {
            remaining.remove(id)?.let { result += it }
        }
        result.addAll(remaining.values)
        return result
    }

    private fun applyListeningOrder(
        stations: List<RadioStation>
    ): List<RadioStation> =
        if (preferences.playMode == QueuePlayMode.MOST_LISTENED) {
            PlaylistLibrary.sortByListeningTime(stations) {
                preferences.listeningTimeMs(it)
            }
        } else {
            stations
        }

    private fun visibleCorrected(
        stations: List<RadioStation>,
        rules: List<StationExclusion>,
        all: Boolean
    ): List<RadioStation> = correctStations(
        StationVisibility.visible(stations, rules, all)
    )

    private fun correctStations(
        stations: List<RadioStation>
    ): List<RadioStation> = immutableList(
        stations.map(::correctStation)
    )

    private fun correctStation(station: RadioStation): RadioStation =
        freezeStation(OfficialStationNames.correct(station))

    private fun distinctStations(
        stations: List<RadioStation>
    ): List<RadioStation> {
        val unique = LinkedHashMap<String, RadioStation>()
        for (station in stations) {
            if (station.channelId !in unique) {
                unique[station.channelId] = station
            }
        }
        return unique.values.toList()
    }

    private fun matches(
        first: RadioStation,
        second: RadioStation
    ): Boolean =
        first.streamUri == second.streamUri ||
            first.channelId == second.channelId

    private fun readSavedState(
        values: Map<String, *>,
        preferLegacyIdentities: Boolean = false
    ): CatalogState {
        val sources = decodeSources(
            values[KEY_SOURCES] as? String ?: "[]"
        )
        val currentFavorites = StationJson.decode(values[KEY_SNAPSHOTS] as? String ?: "[]")
        val favorites = freezeStations(
            if (currentFavorites.isNotEmpty()) {
                currentFavorites
            } else {
                decodeLegacySnapshots(values[KEY_LEGACY_SNAPSHOTS] as? String ?: "[]")
            }
        )
        val currentExclusions = StationVisibility.decode(
            values[KEY_EXCLUSIONS] as? String ?: "[]"
        )
        val decodedExclusions = if (currentExclusions.isNotEmpty()) {
            currentExclusions
        } else {
            StationVisibility.decode(values[KEY_LEGACY_EXCLUSIONS] as? String ?: "[]")
        }
        val exclusions = immutableList(
            decodedExclusions.map { it.copy(station = freezeStation(it.station)) }
        )
        val retained = freezeStations(
            StationJson.decode(values[KEY_RETAINED] as? String ?: "[]")
        )
        val currentIdentities = decodeIdentities(
            values[KEY_IDENTITIES] as? String ?: "{}"
        )
        val legacyIdentities = decodeIdentities(
            values[KEY_LEGACY_IDENTITIES] as? String ?: "{}"
        )
        val identities = LinkedHashMap<String, String>()
        val reservedIds = LinkedHashSet<String>()
        val orderedMaps = if (preferLegacyIdentities && legacyIdentities.isNotEmpty()) {
            listOf(legacyIdentities, currentIdentities)
        } else {
            listOf(currentIdentities, legacyIdentities)
        }
        for (sourceMap in orderedMaps) {
            for ((address, id) in sourceMap) {
                if (address !in identities && id !in reservedIds) {
                    identities[address] = id
                    reservedIds += id
                }
            }
        }

        supplementIdentities(identities, favorites)
        supplementIdentities(identities, exclusions.map { it.station })
        supplementIdentities(identities, retained)

        return withLookupIndex(CatalogState(
            sources = immutableList(sources),
            favorites = favorites,
            exclusions = exclusions,
            allOrder = immutableList(
                decodeOrder(values[KEY_ALL_ORDER] as? String ?: "[]")
            ),
            identities = immutableMap(identities),
            retained = retained
        ))
    }

    private fun decodeLegacySnapshots(raw: String): List<RadioStation> {
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val result = ArrayList<RadioStation>()
        for (index in 0 until array.length()) {
            val record = array.optJSONObject(index) ?: continue
            val id = (record.opt("id") as? String)?.trim().orEmpty()
            val name = (record.opt("name") as? String)?.trim().orEmpty()
            val stream = httpUrlOrNull(
                (record.opt("streamUrl") as? String) ?: (record.opt("stream") as? String)
            ) ?: continue
            if (id.isEmpty() || name.isEmpty()) continue
            val genre = (record.opt("genre") as? String)?.trim().orEmpty()
            val logo = httpUrlOrNull(record.opt("logoUrl") as? String)
            val feedsArray = record.optJSONArray("streams")
            val feeds = ArrayList<AudioFeed>()
            if (feedsArray != null) {
                for (feedIndex in 0 until feedsArray.length()) {
                    val feedObj = feedsArray.optJSONObject(feedIndex) ?: continue
                    val endpoint = httpUrlOrNull(feedObj.opt("url") as? String) ?: continue
                    val kbps = if (feedObj.has("bitrate")) {
                        feedObj.optInt("bitrate", 0)
                    } else {
                        feedObj.optInt("kbps", 0)
                    }
                    feeds += AudioFeed(
                        endpointUrl = endpoint,
                        bitrateKbps = kbps.coerceAtLeast(0),
                        descriptor = (feedObj.opt("label") as? String)?.trim().orEmpty()
                    )
                }
            }
            if (feeds.isEmpty()) {
                val topKbps = if (record.has("bitrate")) {
                    record.optInt("bitrate", 0)
                } else {
                    record.optInt("kbps", 0)
                }.coerceAtLeast(0)
                if (topKbps > 0) {
                    feeds += AudioFeed(
                        endpointUrl = stream,
                        bitrateKbps = topKbps,
                        descriptor = ""
                    )
                }
            }
            result += RadioStation(
                channelId = id,
                title = name,
                streamUri = stream,
                category = genre,
                sourceKind = CatalogSourceKind.USER_LIST,
                alternateFeeds = feeds,
                artworkLink = logo
            )
        }
        return result
    }

    private fun decodeSources(raw: String): List<PlaylistSource> {
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }

        val sources = ArrayList<PlaylistSource>()
        val ids = LinkedHashSet<String>()
        val addresses = LinkedHashSet<String>()

        for (index in 0 until array.length()) {
            if (sources.size >= CatalogLimits.MAX_SOURCES) {
                break
            }

            try {
                val row = array.opt(index) as? JSONObject ?: continue
                val id = row.opt("id") as? String ?: continue
                val storedUrl = row.opt("url") as? String ?: continue
                if (id.isBlank()) {
                    continue
                }

                val storedName = row.opt("name") as? String ?: ""
                val rawCount = row.opt("stationCount") as? Number
                val count = rawCount?.toLong()
                    ?.coerceIn(0L, Int.MAX_VALUE.toLong())
                    ?.toInt()
                    ?: 0

                var source = PlaylistSource(
                    id = id,
                    url = storedUrl,
                    name = PlaylistNames.normalizeStoredName(
                        storedName,
                        storedUrl,
                        "Playlist"
                    ),
                    stationCount = count
                )
                if (!source.isLocal) {
                    source = source.copy(url = remoteAddress(source.url))
                }
                CatalogLimits.sources(listOf(source))

                if (source.id in ids || source.url in addresses) {
                    continue
                }

                sources += source
                ids += source.id
                addresses += source.url
            } catch (_: Exception) {
                // A malformed descriptor does not invalidate neighboring entries.
            }
        }

        return sources
    }

    private fun decodeOrder(raw: String): List<String> {
        val trimmed = raw.trimStart()
        if (trimmed.isEmpty()) return emptyList()
        if (!trimmed.startsWith("[")) {
            val order = LinkedHashSet<String>()
            for (line in raw.lineSequence()) {
                val id = line.trim()
                if (id.isNotEmpty()) order += id
            }
            return order.toList()
        }
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }

        val order = LinkedHashSet<String>()
        for (index in 0 until array.length()) {
            val id = array.opt(index) as? String ?: continue
            if (id.isNotBlank()) {
                order += id
            }
        }
        return order.toList()
    }

    private fun decodeIdentities(
        raw: String
    ): LinkedHashMap<String, String> {
        val identities = LinkedHashMap<String, String>()
        val document = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return identities
        }

        val reserved = LinkedHashSet<String>()
        val keys = document.keys()
        while (keys.hasNext()) {
            val address = keys.next()
            val id = document.opt(address) as? String ?: continue
            if (
                httpUrlOrNull(address) != null &&
                id.isNotBlank() &&
                id.length <= CatalogLimits.MAX_ID &&
                id !in reserved
            ) {
                identities[address] = id
                reserved += id
            }
        }

        return identities
    }

    private fun encodeMetadata(snapshot: CatalogState): Metadata {
        val sources = JSONArray()
        for (source in snapshot.sources) {
            sources.put(
                JSONObject()
                    .put("id", source.id)
                    .put("url", source.url)
                    .put("name", source.name)
                    .put("stationCount", source.stationCount)
            )
        }

        val order = JSONArray()
        for (id in snapshot.allOrder) {
            order.put(id)
        }

        val identities = JSONObject()
        for ((address, id) in snapshot.identities) {
            identities.put(address, id)
        }

        return Metadata(
            sources = sources.toString(),
            favorites = StationJson.encode(snapshot.favorites).toString(),
            exclusions = StationVisibility.encode(snapshot.exclusions),
            allOrder = order.toString(),
            identities = identities.toString(),
            retained = StationJson.encode(snapshot.retained).toString()
        )
    }

    private fun writeMetadata(metadata: Metadata) {
        val editor = libraryPreferences.edit()
        editor.putString(KEY_SOURCES, metadata.sources)
        editor.putString(KEY_SNAPSHOTS, metadata.favorites)
        editor.putString(KEY_EXCLUSIONS, metadata.exclusions)
        editor.putString(KEY_ALL_ORDER, metadata.allOrder)
        editor.putString(KEY_IDENTITIES, metadata.identities)
        editor.putString(KEY_RETAINED, metadata.retained)
        val committed = editor.commit()

        if (!committed) {
            throw IOException("Could not persist the playlist library")
        }
    }

    private fun capturePreferenceValues(): Map<String, Any?> {
        val saved = libraryPreferences.all
        val result = LinkedHashMap<String, Any?>()
        for (key in OWNED_KEYS) {
            if (saved.containsKey(key)) {
                val value = saved[key]
                result[key] = if (value is Set<*>) {
                    LinkedHashSet(value)
                } else {
                    value
                }
            }
        }
        return result
    }

    private fun restorePreferenceValues(
        saved: Map<String, Any?>,
        originalFailure: Throwable
    ) {
        val editor = try {
            libraryPreferences.edit()
        } catch (rollbackFailure: Throwable) {
            suppress(originalFailure, rollbackFailure)
            return
        }

        for (key in OWNED_KEYS) {
            try {
                if (!saved.containsKey(key)) {
                    editor.remove(key)
                    continue
                }

                when (val value = saved[key]) {
                    null -> editor.remove(key)
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> {
                        if (value.any { it !is String }) {
                            throw IOException(
                                "Unsupported saved playlist value"
                            )
                        }
                        val strings = LinkedHashSet<String>()
                        for (entry in value) {
                            if (entry is String) {
                                strings += entry
                            }
                        }
                        editor.putStringSet(key, strings)
                    }
                    else -> throw IOException(
                        "Unsupported saved playlist value"
                    )
                }
            } catch (rollbackFailure: Throwable) {
                suppress(originalFailure, rollbackFailure)
            }
        }

        try {
            if (!editor.commit()) {
                throw IOException("Could not restore the playlist library")
            }
        } catch (rollbackFailure: Throwable) {
            suppress(originalFailure, rollbackFailure)
        }
    }

    private fun cacheFile(address: String): AtomicFile = AtomicFile(
        File(
            cacheDirectory,
            "${PlaylistM3uCodec.stableKey(address)}.m3u"
        )
    )

    private fun readCachedBody(address: String): String =
        cacheFile(address).openRead().use { input ->
            CatalogLimits.readBody(input)
        }

    private fun writeCachedBody(address: String, body: String) {
        if (
            !cacheDirectory.isDirectory &&
            !cacheDirectory.mkdirs() &&
            !cacheDirectory.isDirectory
        ) {
            throw IOException("Could not create the playlist cache")
        }

        val file = cacheFile(address)
        val output = file.startWrite()
        try {
            output.write(body.toByteArray(StandardCharsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Throwable) {
            try {
                file.failWrite(output)
            } catch (rollbackFailure: Throwable) {
                suppress(failure, rollbackFailure)
            }
            throw failure
        }
    }

    private fun deleteUnusedCaches(
        previous: List<PlaylistSource>,
        current: List<PlaylistSource>
    ) {
        val remaining = current.mapTo(LinkedHashSet()) { it.url }
        val obsolete = previous.map { it.url }.distinct()
            .filterNot { it in remaining }
        for (address in obsolete) {
            cacheFile(address).delete()
        }
        cookieStore.pruneUnusedOrigins(
            PlaylistLibrary.remoteSources(current).map { it.url }
        )
    }

    private fun freezeStation(station: RadioStation): RadioStation =
        station.copy(
            alternateFeeds = immutableList(station.alternateFeeds)
        )

    private fun freezeStations(
        stations: List<RadioStation>
    ): List<RadioStation> = immutableList(
        stations.map(::freezeStation)
    )

    private fun <T> immutableList(values: Collection<T>): List<T> =
        Collections.unmodifiableList(ArrayList(values))

    private fun <K, V> immutableMap(values: Map<K, V>): Map<K, V> =
        Collections.unmodifiableMap(LinkedHashMap(values))

    private fun suppress(original: Throwable, secondary: Throwable) {
        if (original !== secondary) {
            original.addSuppressed(secondary)
        }
    }

    companion object {
        const val HTTP_AGENT =
            "StreamingRadio/1.0 (+https://impostorlabs.com)"

        private const val REFRESH_INTERVAL_MS: Long = 300000L
        private const val KEY_SOURCES = "sources"
        private const val KEY_SNAPSHOTS = "starred_snapshots"
        private const val KEY_EXCLUSIONS = "visibility"
        private const val KEY_ALL_ORDER = "all_order"
        private const val KEY_IDENTITIES = "channel_ids"
        private const val KEY_RETAINED = "retained_snapshots"
        private const val KEY_LEGACY_IDENTITIES = "stream_ids"
        private const val KEY_LEGACY_EXCLUSIONS = "station_exclusions"
        private const val KEY_LEGACY_SNAPSHOTS = "detached_favorites"
        private const val KEY_LEGACY_FAVORITE_ORDER = "favorite_order"
        private const val KEY_LEGACY_ALL_ORDER_CUSTOM = "all_order_custom"
        private const val KEY_LEGACY_CATALOG_MIGRATED = "legacy_v49_catalog_migrated"
        private const val KEY_ALL_ORDER_EXPLICIT = "all_order_explicit"
        private const val KEY_STARRED_ORDER_EXPLICIT = "starred_order_explicit"

        private val OWNED_KEYS = listOf(
            KEY_SOURCES,
            KEY_SNAPSHOTS,
            KEY_EXCLUSIONS,
            KEY_ALL_ORDER,
            KEY_IDENTITIES,
            KEY_RETAINED
        )

        private val singletonLock = Any()
        private val liveInstances = LinkedHashSet<StationCatalog>()

        @Volatile
        private var sharedInstance: StationCatalog? = null

        fun get(context: Context): StationCatalog {
            sharedInstance?.let { return it }
            return synchronized(singletonLock) {
                sharedInstance ?: StationCatalog(context).also {
                    sharedInstance = it
                }
            }
        }

        @VisibleForTesting
        fun resetForTest() {
            val instances = synchronized(singletonLock) {
                sharedInstance = null
                liveInstances.toList()
            }
            // Never hold the singleton lock while joining observer work.
            // Directly constructed catalogs own the same resources as the singleton.
            instances.forEach { it.close() }
        }
    }
}
