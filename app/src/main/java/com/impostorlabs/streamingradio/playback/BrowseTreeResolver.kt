package com.impostorlabs.streamingradio.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.COLLECTION_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.PHONE_SELECTION_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATALOG
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATEGORIES
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATEGORY_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CURRENT
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_HISTORY
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_HOME
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_LISTS
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_STARRED

@androidx.annotation.OptIn(UnstableApi::class)
internal class BrowseTreeResolver(
    private val catalog: StationCatalog,
    private val settings: AppPreferences,
    private val composer: SessionMetadataComposer,
    private val isAutomotive: Boolean
) {
    private class CollectionDescriptor(
        val title: () -> String,
        val stations: () -> List<RadioStation>,
        val available: () -> Boolean = { true }
    )

    private val fixedCollections = mapOf(
        ROUTE_CURRENT to CollectionDescriptor(
            title = { label(activeParent()) },
            stations = { members(activeParent()) }
        ),
        ROUTE_STARRED to CollectionDescriptor(
            title = { "Favorites" },
            stations = catalog::starred
        ),
        ROUTE_CATALOG to CollectionDescriptor(
            title = { "All stations" },
            stations = catalog::all
        ),
        ROUTE_HISTORY to CollectionDescriptor(
            title = { "History" },
            stations = catalog::history
        )
    )

    fun root(): MediaItem = node(ROUTE_HOME)

    fun rootExtras(): Bundle = Bundle().apply {
        putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
        putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
        putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
        putBoolean("android.media.browse.SEARCH_SUPPORTED", false)
    }

    fun activeParent(): String {
        val selectedAddress = canonicalParent(settings.activeBrowseParent)
        if (selectedAddress == ROUTE_CURRENT) return ROUTE_CATALOG
        return selectedAddress.takeIf {
            collectionAt(it)?.available() == true
        } ?: ROUTE_CATALOG
    }

    fun canonicalParent(raw: String): String {
        val unwrapped = SELECTION_PREFIXES.fold(raw.trim(), ::removeSelectionPrefix)
        val address = if (unwrapped.startsWith("playlist/")) {
            "/$unwrapped"
        } else {
            unwrapped
        }
        val encodedPrefix = ENCODED_PATH_PREFIXES.firstOrNull {
            address.startsWith(it)
        } ?: return address
        val component = address.removePrefix(encodedPrefix)
        return encodedPrefix + Uri.encode(Uri.decode(component))
    }

    fun isCollection(parentId: String): Boolean =
        collectionAt(canonicalParent(parentId))?.available() == true

    fun label(parentId: String): String {
        val address = canonicalParent(parentId)
        return FOLDER_TITLES[address] ?: collectionAt(address)?.title() ?: "Stations"
    }

    fun members(parentId: String): List<RadioStation> =
        collectionAt(canonicalParent(parentId))?.stations() ?: emptyList()

    fun children(
        parentId: String,
        page: Int,
        pageSize: Int
    ): ImmutableList<MediaItem>? {
        val address = canonicalParent(parentId)
        if (!knownNode(address)) return null
        if (page < 0 || pageSize <= 0) return ImmutableList.of()

        val folders = childAddresses(address)
        val visibleItems = if (folders != null) {
            BrowsePage.map(folders, page, pageSize, ::node)
        } else {
            BrowsePage.map(members(address), page, pageSize) {
                stationItem(it, address)
            }
        }
        return ImmutableList.copyOf(visibleItems)
    }

    fun item(mediaId: String): MediaItem? {
        val address = canonicalParent(mediaId)
        if (knownNode(address)) return node(address)

        val station = catalog.findByMediaId(address) ?: return null
        val scope = collectionScope(RadioStation.extractScopeParent(address))
        return stationItem(station, scope)
    }

    fun stationItem(
        station: RadioStation,
        scopeParent: String? = null
    ): MediaItem {
        val scope = collectionScope(scopeParent)
        val scopedId = scope?.let {
            RadioStation.scopedMediaId(station.sessionItemId, it)
        } ?: station.sessionItemId

        return MediaItem.Builder()
            .setMediaId(scopedId)
            .setUri(station.streamUri)
            .setMediaMetadata(stationMetadata(station, scope))
            .build()
    }

    private fun collectionAt(address: String): CollectionDescriptor? {
        fixedCollections[address]?.let { return it }
        return when {
            address.startsWith(ROUTE_CATEGORY_PREFIX) -> {
                val category = Uri.decode(address.removePrefix(ROUTE_CATEGORY_PREFIX))
                CollectionDescriptor(
                    title = { category },
                    stations = { catalog.channelsInCategory(category) },
                    available = { category in catalog.categories() }
                )
            }

            address.startsWith(PLAYLIST_PREFIX) -> {
                val sourceId = Uri.decode(address.removePrefix(PLAYLIST_PREFIX))
                CollectionDescriptor(
                    title = {
                        catalog.playlists().firstOrNull { it.id == sourceId }?.name
                            ?: "Playlist"
                    },
                    stations = { catalog.sourceStations(sourceId) },
                    available = { catalog.playlists().any { it.id == sourceId } }
                )
            }

            else -> null
        }
    }

    private fun childAddresses(address: String): List<String>? = when (address) {
        ROUTE_HOME -> if (isAutomotive) AUTOMOTIVE_ROOT else PHONE_ROOT
        ROUTE_LISTS -> COLLECTION_FOLDERS + catalog.playlists().map {
            PLAYLIST_PREFIX + Uri.encode(it.id)
        }
        ROUTE_CATEGORIES -> catalog.categories().map {
            ROUTE_CATEGORY_PREFIX + Uri.encode(it)
        }
        else -> null
    }

    private fun knownNode(address: String): Boolean =
        address in FOLDER_TITLES || collectionAt(address)?.available() == true

    private fun collectionScope(raw: String?): String? =
        raw?.let(::canonicalParent)?.takeIf(::isCollection)

    private fun stationMetadata(station: RadioStation, scope: String?): MediaMetadata {
        val composed = composer.composeStationItemMetadata(station, scope?.let(::label))
        if (!isAutomotive || scope != ROUTE_CURRENT) return composed

        return composed.buildUpon()
            .setTitle(station.title)
            .setDisplayTitle(station.title)
            .setArtist(null)
            .setAlbumArtist(null)
            .setAlbumTitle(null)
            .setSubtitle(null)
            .setDescription(null)
            .build()
    }

    private fun node(address: String): MediaItem {
        val title = label(address)
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(isCollection(address))
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .setExtras(if (address == ROUTE_HOME) rootExtras() else Bundle())
            .build()

        return MediaItem.Builder()
            .setMediaId(address)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun removeSelectionPrefix(address: String, prefix: String): String {
        val hasBoundary = address == prefix ||
            address.startsWith("$prefix/") ||
            address.startsWith("$prefix${RadioStation.CHANNEL_PREFIX}")
        if (!hasBoundary) return address

        val remainder = address.removePrefix(prefix)
        return if (remainder.startsWith(PLAYLIST_PREFIX)) {
            remainder
        } else {
            remainder.trimStart('/')
        }
    }

    private companion object {
        const val PLAYLIST_PREFIX = "/playlist/"

        val SELECTION_PREFIXES = listOf(PHONE_SELECTION_PREFIX, COLLECTION_PREFIX)
        val ENCODED_PATH_PREFIXES = listOf(ROUTE_CATEGORY_PREFIX, PLAYLIST_PREFIX)

        val FOLDER_TITLES = mapOf(
            ROUTE_HOME to "Streaming Radio",
            ROUTE_LISTS to "Playlists",
            ROUTE_CATEGORIES to "Categories"
        )

        val AUTOMOTIVE_ROOT = listOf(ROUTE_CURRENT, ROUTE_LISTS)
        val PHONE_ROOT = listOf(
            ROUTE_STARRED,
            ROUTE_CATALOG,
            ROUTE_LISTS,
            ROUTE_HISTORY,
            ROUTE_CATEGORIES
        )
        val COLLECTION_FOLDERS = listOf(
            ROUTE_CATALOG,
            ROUTE_STARRED,
            ROUTE_HISTORY,
            ROUTE_CATEGORIES
        )
    }
}
