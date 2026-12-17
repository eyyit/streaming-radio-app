package com.impostorlabs.streamingradio.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.impostorlabs.streamingradio.data.AppPreferences
import com.impostorlabs.streamingradio.data.RadioStation
import com.impostorlabs.streamingradio.data.StationCatalog
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.CMD_ID_STAR_ADD
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.CMD_ID_STAR_REMOVE
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.COLLECTION_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.PHONE_SELECTION_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATALOG
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATEGORIES
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CATEGORY_PREFIX
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_CURRENT
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_DISCOVER
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_HISTORY
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_HOME
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_LISTS
import com.impostorlabs.streamingradio.playback.StreamingRadioService.Companion.ROUTE_STARRED

@androidx.annotation.OptIn(UnstableApi::class)
internal class BrowseTreeResolver(
    private val context: Context,
    private val catalog: StationCatalog,
    private val settings: AppPreferences,
    private val composer: SessionMetadataComposer,
    private val isAutomotive: Boolean,
    private val discoverStations: () -> List<RadioStation> = { emptyList() },
    private val isAndroidAuto: Boolean = false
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
        ),
        ROUTE_DISCOVER to CollectionDescriptor(
            title = { "Discover" },
            stations = discoverStations
        )
    )

    fun root(): MediaItem = node(ROUTE_HOME)

    fun recentRoot(): MediaItem = node(ROUTE_RECENT_ROOT)

    fun rootExtras(): Bundle = Bundle().apply {
        putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
        putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
        putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
        putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
        putParcelableArrayList(
            KEY_CUSTOM_BROWSER_ACTION_ROOT_LIST,
            browseActionsRootList()
        )
    }

    private fun browseActionsRootList(): ArrayList<Bundle> {
        fun actionBundle(id: String, label: String, iconName: String): Bundle = Bundle().apply {
            putString(KEY_CUSTOM_BROWSER_ACTION_ID, id)
            putString(KEY_CUSTOM_BROWSER_ACTION_LABEL, label)
            putString(
                KEY_CUSTOM_BROWSER_ACTION_ICON_URI,
                ArtworkContentProvider.drawableContentUri(context, iconName).toString()
            )
        }
        return arrayListOf(
            actionBundle(CMD_ID_STAR_ADD, "Add to Favorites", "ic_star_outline_aa"),
            actionBundle(CMD_ID_STAR_REMOVE, "Remove from Favorites", "ic_star_filled_aa")
        )
    }

    fun activeParent(): String {
        val selectedAddress = canonicalParent(settings.activeBrowseParent)
        if (selectedAddress == ROUTE_CURRENT || selectedAddress == ROUTE_DISCOVER) {
            return ROUTE_CATALOG
        }
        return selectedAddress.takeIf { address ->
            collectionAt(address)?.available() == true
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

    fun childCount(parentId: String): Int {
        val address = canonicalParent(parentId)
        if (address == ROUTE_RECENT_ROOT) {
            return if (catalog.preferredResumeStation() != null) 1 else 0
        }
        if (!knownNode(address)) return 0
        return childAddresses(address)?.size ?: members(address).size
    }

    fun children(
        parentId: String,
        page: Int,
        pageSize: Int
    ): ImmutableList<MediaItem>? {
        val address = canonicalParent(parentId)
        if (address == ROUTE_RECENT_ROOT) {
            if (page < 0 || pageSize <= 0) return ImmutableList.of()
            val resume = catalog.preferredResumeStation() ?: return ImmutableList.of()
            val starred = settings.starredIds
            val list = BrowsePage.map(listOf(resume), page, pageSize) {
                stationItem(it, activeParent(), starred)
            }
            return ImmutableList.copyOf(list)
        }
        if (!knownNode(address)) return null
        if (page < 0 || pageSize <= 0) return ImmutableList.of()

        val folders = childAddresses(address)
        val visibleItems = if (folders != null) {
            val mapper: (String) -> MediaItem =
                if (isAutomotive && address == ROUTE_LISTS) ::collectionItem else ::node
            BrowsePage.map(folders, page, pageSize, mapper)
        } else {
            val starred = settings.starredIds
            BrowsePage.map(members(address), page, pageSize) {
                stationItem(it, address, starred)
            }
        }
        return ImmutableList.copyOf(visibleItems)
    }

    fun item(mediaId: String): MediaItem? {
        val address = canonicalParent(mediaId)
        if (knownNode(address)) return node(address)

        val channelId = RadioStation.parseChannelId(address)
        val station = catalog.findByMediaId(address)
            ?: discoverStations().firstOrNull { it.channelId == channelId }
            ?: return null
        val scope = collectionScope(RadioStation.extractScopeParent(address))
        return stationItem(station, scope)
    }

    fun stationItem(
        station: RadioStation,
        scopeParent: String? = null,
        starredIds: Set<String> = settings.starredIds
    ): MediaItem {
        val scope = collectionScope(scopeParent)
        val scopedId = scope?.let {
            RadioStation.scopedMediaId(station.sessionItemId, it)
        } ?: station.sessionItemId

        return MediaItem.Builder()
            .setMediaId(scopedId)
            .setUri(station.streamUri)
            .setMediaMetadata(stationMetadata(station, scope, starredIds))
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
        ROUTE_HOME -> when {
            isAutomotive -> if (catalog.all().isEmpty()) AUTOMOTIVE_EMPTY_ROOT else AUTOMOTIVE_ROOT
            isAndroidAuto -> ANDROID_AUTO_ROOT
            else -> PHONE_ROOT
        }
        ROUTE_LISTS -> {
            val base = if (isAutomotive) AUTOMOTIVE_COLLECTION_FOLDERS else COLLECTION_FOLDERS
            base + catalog.playlists().map {
                PLAYLIST_PREFIX + Uri.encode(it.id)
            }
        }
        ROUTE_CATEGORIES -> catalog.categories().map {
            ROUTE_CATEGORY_PREFIX + Uri.encode(it)
        }
        else -> null
    }

    private fun knownNode(address: String): Boolean =
        address == ROUTE_RECENT_ROOT ||
            address in FOLDER_TITLES ||
            collectionAt(address)?.available() == true

    private fun collectionScope(raw: String?): String? =
        raw?.let(::canonicalParent)?.takeIf(::isCollection)

    private fun stationMetadata(
        station: RadioStation,
        scope: String?,
        starredIds: Set<String>
    ): MediaMetadata {
        val composed = composer.composeStationItemMetadata(
            station,
            scope?.let(::label),
            androidAuto = isAndroidAuto
        )
        val isStarred = station.channelId in starredIds
        val mergedExtras = Bundle(composed.extras ?: Bundle.EMPTY).apply {
            if (isAutomotive || isAndroidAuto) {
                putInt("android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT", 1)
            }
            putStringArrayList(
                KEY_CUSTOM_BROWSER_ACTION_ID_LIST,
                arrayListOf(if (isStarred) CMD_ID_STAR_REMOVE else CMD_ID_STAR_ADD)
            )
        }
        if (!isAutomotive) {
            return composed.buildUpon()
                .setExtras(mergedExtras)
                .build()
        }

        return composed.buildUpon()
            .setTitle(station.title)
            .setDisplayTitle(station.title)
            .setArtist(null)
            .setAlbumArtist(null)
            .setAlbumTitle(null)
            .setSubtitle(null)
            .setDescription(null)
            .setExtras(mergedExtras)
            .build()
    }

    private fun collectionItem(address: String): MediaItem {
        val title = label(address)
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
            .setExtras(Bundle())
            .build()
        return MediaItem.Builder()
            .setMediaId(address)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun node(address: String): MediaItem {
        val title = label(address)
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(isCollection(address))
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .setExtras(if (address == ROUTE_HOME) rootExtras() else Bundle())
        if (isAndroidAuto) {
            ANDROID_AUTO_FOLDER_ICONS[address]?.let { iconName ->
                metadataBuilder.setArtworkUri(
                    ArtworkContentProvider.drawableContentUri(context, iconName)
                )
            }
        }
        val metadata = metadataBuilder.build()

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
        const val ROUTE_RECENT_ROOT = "/recent-resume"
        const val KEY_CUSTOM_BROWSER_ACTION_ROOT_LIST =
            "androidx.media.utils.extras.CUSTOM_BROWSER_ACTION_ROOT_LIST"
        const val KEY_CUSTOM_BROWSER_ACTION_ID_LIST =
            "androidx.media.utils.extras.CUSTOM_BROWSER_ACTION_ID_LIST"
        const val KEY_CUSTOM_BROWSER_ACTION_ID =
            "androidx.media.utils.extras.KEY_CUSTOM_BROWSER_ACTION_ID"
        const val KEY_CUSTOM_BROWSER_ACTION_LABEL =
            "androidx.media.utils.extras.KEY_CUSTOM_BROWSER_ACTION_LABEL"
        const val KEY_CUSTOM_BROWSER_ACTION_ICON_URI =
            "androidx.media.utils.extras.KEY_CUSTOM_BROWSER_ACTION_ICON_URI"

        val SELECTION_PREFIXES = listOf(PHONE_SELECTION_PREFIX, COLLECTION_PREFIX)
        val ENCODED_PATH_PREFIXES = listOf(ROUTE_CATEGORY_PREFIX, PLAYLIST_PREFIX)

        val FOLDER_TITLES = mapOf(
            ROUTE_HOME to "Streaming Radio",
            ROUTE_LISTS to "Playlists",
            ROUTE_CATEGORIES to "Categories",
            ROUTE_DISCOVER to "Discover",
            ROUTE_RECENT_ROOT to "Recent"
        )

        val AUTOMOTIVE_EMPTY_ROOT = listOf(ROUTE_DISCOVER)
        val AUTOMOTIVE_ROOT = listOf(ROUTE_CURRENT, ROUTE_LISTS, ROUTE_DISCOVER)
        val ANDROID_AUTO_ROOT = listOf(
            ROUTE_STARRED,
            ROUTE_CATALOG,
            ROUTE_LISTS,
            ROUTE_HISTORY
        )
        val PHONE_ROOT = listOf(
            ROUTE_STARRED,
            ROUTE_CATALOG,
            ROUTE_HISTORY,
            ROUTE_CATEGORIES
        )
        val ANDROID_AUTO_FOLDER_ICONS = mapOf(
            ROUTE_STARRED to "ic_star_filled_aa",
            ROUTE_CATALOG to "ic_radio",
            ROUTE_LISTS to "ic_control_list",
            ROUTE_HISTORY to "ic_session_most_listened",
            ROUTE_CATEGORIES to "ic_control_grid"
        )
        val AUTOMOTIVE_COLLECTION_FOLDERS = listOf(
            ROUTE_CATALOG,
            ROUTE_STARRED
        )
        val COLLECTION_FOLDERS = listOf(
            ROUTE_CATALOG,
            ROUTE_STARRED,
            ROUTE_HISTORY,
            ROUTE_CATEGORIES
        )
    }
}
