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
import android.graphics.BitmapFactory
import com.impostorlabs.streamingradio.playback.ArtworkAccessPolicy
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

data class StreamBufferTier(
    val title: String,
    val floorMs: Int,
    val ceilingMs: Int,
    val initialPlayMs: Int,
    val rebufferPlayMs: Int
) {
    companion object {
        const val DEFAULT_TIER: Int = 1

        val TIERS: List<StreamBufferTier> = listOf(
            StreamBufferTier(
                title = "Fast start (1.2 s start, 12 s buffer)",
                floorMs = 12_000,
                ceilingMs = 24_000,
                initialPlayMs = 1_200,
                rebufferPlayMs = 3_000
            ),
            StreamBufferTier(
                title = "Balanced (2.2 s start, 32 s buffer)",
                floorMs = 32_000,
                ceilingMs = 64_000,
                initialPlayMs = 2_200,
                rebufferPlayMs = 4_500
            ),
            StreamBufferTier(
                title = "Commute (3.5 s start, 75 s buffer)",
                floorMs = 75_000,
                ceilingMs = 130_000,
                initialPlayMs = 3_500,
                rebufferPlayMs = 7_500
            ),
            StreamBufferTier(
                title = "Extended (5.0 s start, 150 s buffer)",
                floorMs = 150_000,
                ceilingMs = 240_000,
                initialPlayMs = 5_000,
                rebufferPlayMs = 10_000
            )
        )
    }
}

val AppearanceTheme.MIDNIGHT: AppearanceTheme
    get() = this

class AppPreferences(context: Context) {
    private val appContext: Context = context.applicationContext
    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!readBoolean(KEY_LEGACY_MIGRATED, false)) {
            migrateLegacyPreferences()
        }
        val current = starredIds
        if (mutableStarredFlow.value != current) {
            synchronized(operationLock) {
                mutableStarredFlow.value = starredIds
            }
        }
    }

    var onlineArtworkEnabled: Boolean
        get() = readBoolean(KEY_ONLINE_ARTWORK, true)
        set(value) {
            writeBoolean(KEY_ONLINE_ARTWORK, value)
        }

    var artworkTransitionsEnabled: Boolean
        get() = readBoolean(KEY_ARTWORK_TRANSITIONS, true)
        set(value) {
            writeBoolean(KEY_ARTWORK_TRANSITIONS, value)
        }

    var showReleaseYear: Boolean
        get() = readBoolean(KEY_SHOW_RELEASE_YEAR, true)
        set(value) {
            writeBoolean(KEY_SHOW_RELEASE_YEAR, value)
        }

    var showAudioQuality: Boolean
        get() = readBoolean(KEY_SHOW_AUDIO_QUALITY, false)
        set(value) {
            writeBoolean(KEY_SHOW_AUDIO_QUALITY, value)
        }

    var bufferTierIndex: Int
        get() {
            val stored = readOrDefault(StreamBufferTier.DEFAULT_TIER) {
                preferences.getInt(KEY_BUFFER_TIER, StreamBufferTier.DEFAULT_TIER)
            }
            return stored.coerceIn(0, StreamBufferTier.TIERS.lastIndex)
        }
        set(value) {
            preferences.edit()
                .putInt(KEY_BUFFER_TIER, value.coerceIn(0, StreamBufferTier.TIERS.lastIndex))
                .apply()
        }

    var remotePlaylistLinks: List<String>
        get() {
            val stored = readString(KEY_REMOTE_PLAYLISTS) ?: return emptyList()
            val decoded = decodeStringArray(stored)
            val values = when {
                decoded != null -> decoded
                stored.trimStart().startsWith("[") -> return emptyList()
                else -> stored.lineSequence().toList()
            }
            return normalizeRemoteLinks(values)
        }
        set(value) {
            writeStringArray(KEY_REMOTE_PLAYLISTS, normalizeRemoteLinks(value))
        }

    var starredIds: Set<String>
        get() {
            val stored = readOrDefault<Set<String>?>(null) {
                preferences.getStringSet(KEY_STARRED, null)
            }
            return stored.orEmpty().toSet()
        }
        set(value) {
            synchronized(operationLock) {
                persistStarred(value)
            }
        }

    var historyIds: List<String>
        get() = normalizeHistory(readStringArray(KEY_HISTORY))
        set(value) {
            writeStringArray(KEY_HISTORY, normalizeHistory(value))
        }

    var mostListenedModeEnabled: Boolean
        get() = readBoolean(KEY_MOST_LISTENED_ENABLED, false)
        set(value) {
            synchronized(operationLock) {
                val editor = preferences.edit()
                    .putBoolean(KEY_MOST_LISTENED_ENABLED, value)

                if (!value && storedPlayMode() == QueuePlayMode.MOST_LISTENED) {
                    editor.putString(KEY_PLAY_MODE, QueuePlayMode.SAVED_ORDER.storageKey)
                }

                editor.apply()
            }
        }

    var playMode: QueuePlayMode
        get() {
            val stored = storedPlayMode() ?: QueuePlayMode.SAVED_ORDER
            return stored.effective(mostListenedModeEnabled)
        }
        set(value) {
            synchronized(operationLock) {
                val effective = value.effective(mostListenedModeEnabled)
                writeString(KEY_PLAY_MODE, effective.storageKey)
            }
        }

    var randomStationOrder: Boolean
        get() = playMode == QueuePlayMode.SHUFFLE
        set(value) {
            playMode = if (value) QueuePlayMode.SHUFFLE else QueuePlayMode.SAVED_ORDER
        }

    var presetOrder: List<String>
        get() = readStringArray(KEY_PRESET_ORDER)
        set(value) {
            writeStringArray(KEY_PRESET_ORDER, value)
        }

    var activeBrowseParent: String
        get() = readString(KEY_ACTIVE_BROWSE).orEmpty()
        set(value) {
            writeString(KEY_ACTIVE_BROWSE, value)
        }

    var catalogSortMode: LibrarySortOrder
        get() {
            val stored = readString(KEY_CATALOG_SORT)
            return LibrarySortOrder.entries.firstOrNull { it.name == stored }
                ?: LibrarySortOrder.DEFAULT
        }
        set(value) {
            writeString(KEY_CATALOG_SORT, value.name)
        }

    var appearanceTheme: AppearanceTheme
        get() = AppearanceTheme.MIDNIGHT
        set(value) {
            require(value === AppearanceTheme.MIDNIGHT)
            writeString(KEY_APPEARANCE_THEME, "MIDNIGHT")
        }

    fun toggleStar(channelId: String): Boolean = synchronized(operationLock) {
        val updated = starredIds.toMutableSet()
        val nowStarred = if (updated.remove(channelId)) {
            false
        } else {
            updated.add(channelId)
            true
        }

        persistStarred(updated)
        if (nowStarred) {
            val currentOrder = presetOrder
            if (currentOrder.isNotEmpty() && channelId !in currentOrder) {
                presetOrder = currentOrder + channelId
            }
        }
        nowStarred
    }

    fun recordVisit(channelId: String) {
        if (channelId.isBlank()) return

        synchronized(operationLock) {
            historyIds = listOf(channelId) + historyIds
        }
    }

    fun cyclePlayMode(): QueuePlayMode = synchronized(operationLock) {
        val nextMode = playMode.next(mostListenedModeEnabled)
        playMode = nextMode
        nextMode
    }

    fun customArtworkPath(channelId: String): String? =
        readString(customArtworkKey(channelId))?.takeUnless { it.isBlank() }

    fun saveCustomArtworkPath(channelId: String, path: String?) {
        customArtworkEditor(channelId, path).apply()
    }

    fun saveCustomArtworkPathSync(channelId: String, path: String?): Boolean =
        customArtworkEditor(channelId, path).commit()

    fun listeningTimeMs(channelId: String): Long {
        val stored = readOrDefault(0L) {
            preferences.getLong(listeningTimeKey(channelId), 0L)
        }
        return stored.coerceAtLeast(0L)
    }

    fun addListeningTimeMs(channelId: String, deltaMs: Long) {
        if (deltaMs <= 0L) return

        synchronized(operationLock) {
            val current = listeningTimeMs(channelId)
            val updated = if (deltaMs > Long.MAX_VALUE - current) {
                Long.MAX_VALUE
            } else {
                current + deltaMs
            }

            preferences.edit()
                .putLong(listeningTimeKey(channelId), updated)
                .apply()
        }
    }

    fun observeChanges(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    fun stopObservingChanges(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private inline fun <T> readOrDefault(defaultValue: T, read: () -> T): T =
        try {
            read()
        } catch (_: ClassCastException) {
            defaultValue
        }

    private fun readBoolean(key: String, defaultValue: Boolean): Boolean =
        readOrDefault(defaultValue) {
            preferences.getBoolean(key, defaultValue)
        }

    private fun readString(key: String): String? =
        readOrDefault<String?>(null) {
            preferences.getString(key, null)
        }

    private fun writeBoolean(key: String, value: Boolean) {
        preferences.edit().putBoolean(key, value).apply()
    }

    private fun writeString(key: String, value: String) {
        preferences.edit().putString(key, value).apply()
    }

    private fun readStringArray(key: String): List<String> {
        val stored = readString(key) ?: return emptyList()
        return decodeStringArray(stored).orEmpty()
    }

    private fun decodeStringArray(encoded: String): List<String>? =
        try {
            val array = JSONArray(encoded)
            buildList {
                for (index in 0 until array.length()) {
                    val element = array.opt(index)
                    if (element is String) {
                        add(element)
                    }
                }
            }
        } catch (_: Exception) {
            null
        }

    private fun migrateLegacyPreferences() {
        synchronized(migrationLock) {
            if (readBoolean(KEY_LEGACY_MIGRATED, false)) return
            val legacy = appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            val entries = legacy.all
            if (entries.isEmpty()) {
                synchronized(operationLock) {
                    if (!readBoolean(KEY_LEGACY_MIGRATED, false)) {
                        preferences.edit().putBoolean(KEY_LEGACY_MIGRATED, true).commit()
                    }
                }
                return
            }

            // Perform bounded file copy, validation, and atomic rename under migrationLock
            // (outside operationLock so steady-state preference writes never stall on disk I/O
            // and concurrent startup threads never race on the same destination file).
            val preparedArtwork = LinkedHashMap<String, LegacyArtworkMigration>()
            for ((key, value) in entries) {
                if (key.startsWith("logo_custom_") && value is String && value.isNotBlank()) {
                    val channelId = key.removePrefix("logo_custom_")
                    if (channelId.isNotBlank() && customArtworkPath(channelId) == null) {
                        preparedArtwork[channelId] = migrateLegacyCustomArtworkFile(channelId, value)
                    }
                }
            }

            synchronized(operationLock) {
                migrateLegacyPreferencesLocked(entries, preparedArtwork)
                mutableStarredFlow.value = starredIds
            }
        }
    }

    private fun migrateLegacyPreferencesLocked(
        entries: Map<String, *>,
        preparedArtwork: Map<String, LegacyArtworkMigration>
    ) {
        if (readBoolean(KEY_LEGACY_MIGRATED, false)) return
        if (entries.isEmpty()) {
            preferences.edit().putBoolean(KEY_LEGACY_MIGRATED, true).commit()
            return
        }

        val editor = preferences.edit()
        if (!preferences.contains(KEY_ONLINE_ARTWORK) && entries["online_artwork_enabled"] is Boolean) {
            editor.putBoolean(KEY_ONLINE_ARTWORK, entries["online_artwork_enabled"] as Boolean)
        }
        if (!preferences.contains(KEY_ARTWORK_TRANSITIONS) && entries["artwork_transitions_enabled"] is Boolean) {
            editor.putBoolean(KEY_ARTWORK_TRANSITIONS, entries["artwork_transitions_enabled"] as Boolean)
        }
        if (!preferences.contains(KEY_SHOW_RELEASE_YEAR) && entries["enrich_with_album"] is Boolean) {
            editor.putBoolean(KEY_SHOW_RELEASE_YEAR, entries["enrich_with_album"] as Boolean)
        }
        if (!preferences.contains(KEY_BUFFER_TIER) && entries["buffer_profile"] is Int) {
            val tier = (entries["buffer_profile"] as Int)
                .coerceIn(0, StreamBufferTier.TIERS.lastIndex)
            editor.putInt(KEY_BUFFER_TIER, tier)
        }
        val legacyMostListenedEnabled = when {
            entries["most_listened_mode_enabled"] is Boolean ->
                entries["most_listened_mode_enabled"] as Boolean
            entries["sort_by_listening_time"] == true -> true
            else -> null
        }
        if (!preferences.contains(KEY_MOST_LISTENED_ENABLED) && legacyMostListenedEnabled != null) {
            editor.putBoolean(KEY_MOST_LISTENED_ENABLED, legacyMostListenedEnabled)
        }
        if (!preferences.contains(KEY_PLAY_MODE)) {
            val rawMode = entries["play_mode"] as? String
            val parsedMode = QueuePlayMode.fromStorage(rawMode)
                ?: when {
                    entries["sort_by_listening_time"] == true -> QueuePlayMode.MOST_LISTENED
                    entries["random_station_order"] == true -> QueuePlayMode.SHUFFLE
                    else -> null
                }
            if (parsedMode != null) {
                editor.putString(KEY_PLAY_MODE, parsedMode.storageKey)
            }
        }
        if (!preferences.contains(KEY_ACTIVE_BROWSE)) {
            val legacyBrowse = entries["active_browse_parent"] as? String
            mapLegacyBrowseParent(legacyBrowse)?.let { mapped ->
                editor.putString(KEY_ACTIVE_BROWSE, mapped)
            }
        }
        if (starredIds.isEmpty()) {
            val legacyFavs = (entries["favourites"] as? Set<*>)
                ?.filterIsInstance<String>()
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
            if (legacyFavs.isNotEmpty()) {
                editor.putStringSet(KEY_STARRED, legacyFavs)
            }
        }
        if (historyIds.isEmpty()) {
            val legacyRecent = decodeLegacyStringList(entries["recent"] as? String)
            if (legacyRecent.isNotEmpty()) {
                editor.putString(KEY_HISTORY, encodeStringArray(normalizeHistory(legacyRecent)))
            }
        }
        if (presetOrder.isEmpty()) {
            val legacyOrder = decodeLegacyStringList(entries["preset_order"] as? String)
            if (legacyOrder.isNotEmpty()) {
                editor.putString(KEY_PRESET_ORDER, encodeStringArray(legacyOrder))
            }
        }
        if (remotePlaylistLinks.isEmpty()) {
            val legacyM3u = entries["user_m3u"] as? String
            val links = normalizeRemoteLinks(decodeLegacyStringList(legacyM3u))
            if (links.isNotEmpty()) {
                editor.putString(KEY_REMOTE_PLAYLISTS, encodeStringArray(links))
            }
        }
        for ((key, value) in entries) {
            if (key.startsWith("listen_ms_") && value is Long && value > 0L) {
                val channelId = key.removePrefix("listen_ms_")
                if (channelId.isNotBlank() && listeningTimeMs(channelId) < value) {
                    editor.putLong(listeningTimeKey(channelId), value)
                }
            } else if (key.startsWith("logo_custom_") && value is String && value.isNotBlank()) {
                val channelId = key.removePrefix("logo_custom_")
                if (channelId.isNotBlank() && customArtworkPath(channelId) == null) {
                    val outcome = preparedArtwork[channelId] ?: LegacyArtworkMigration.KeepOriginal
                    when (outcome) {
                        is LegacyArtworkMigration.Migrated ->
                            editor.putString(customArtworkKey(channelId), outcome.path)
                        LegacyArtworkMigration.KeepOriginal ->
                            editor.putString(customArtworkKey(channelId), value)
                        LegacyArtworkMigration.RejectCorrupt -> Unit
                    }
                }
            }
        }
        editor.putBoolean(KEY_LEGACY_MIGRATED, true)
        editor.commit()
    }

    private sealed interface LegacyArtworkMigration {
        data class Migrated(val path: String) : LegacyArtworkMigration
        object KeepOriginal : LegacyArtworkMigration
        object RejectCorrupt : LegacyArtworkMigration
    }

    private fun migrateLegacyCustomArtworkFile(
        channelId: String,
        rawPath: String
    ): LegacyArtworkMigration {
        val baseName = rawPath.substringAfterLast('/').trim()
        if (baseName.isEmpty() || baseName == "." || baseName == "..") {
            return LegacyArtworkMigration.KeepOriginal
        }
        val ext = baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext !in setOf("jpg", "jpeg", "png")) {
            return LegacyArtworkMigration.KeepOriginal
        }
        return try {
            val filesRoot = appContext.filesDir.canonicalFile
            val legacyDir = File(filesRoot, "logo-custom")
            if (!legacyDir.isDirectory || legacyDir.absoluteFile != legacyDir.canonicalFile) {
                return LegacyArtworkMigration.KeepOriginal
            }
            val legacyFile = File(legacyDir, baseName)
            if (!legacyFile.exists()) {
                return LegacyArtworkMigration.KeepOriginal
            }
            if (!legacyFile.isFile ||
                legacyFile.absoluteFile != legacyFile.canonicalFile ||
                legacyFile.parentFile?.canonicalFile != legacyDir.canonicalFile
            ) {
                return LegacyArtworkMigration.RejectCorrupt
            }
            val sourceLength = legacyFile.length()
            if (sourceLength !in 1L..MAX_LEGACY_ARTWORK_BYTES) {
                return LegacyArtworkMigration.RejectCorrupt
            }
            val customDir = File(filesRoot, "custom-art")
            if (!customDir.exists()) customDir.mkdirs()
            if (!customDir.isDirectory || customDir.absoluteFile != customDir.canonicalFile) {
                return LegacyArtworkMigration.RejectCorrupt
            }
            val key = PlaylistM3uCodec.stableKey(channelId)
            val destination = File(customDir, "$key.$ext")
            if (destination.isFile &&
                destination.length() == sourceLength &&
                isValidLegacyImageFile(destination, ext)
            ) {
                return LegacyArtworkMigration.Migrated(destination.absolutePath)
            }
            val tempFile = File.createTempFile(".$key.", ".tmp", customDir)
            try {
                if (!copyBounded(legacyFile, tempFile, MAX_LEGACY_ARTWORK_BYTES)) {
                    return LegacyArtworkMigration.RejectCorrupt
                }
                if (!isValidLegacyImageFile(tempFile, ext)) {
                    return LegacyArtworkMigration.RejectCorrupt
                }
                val renamed = tempFile.renameTo(destination) ||
                    ((!destination.exists() || destination.delete()) && tempFile.renameTo(destination))
                if (!renamed) {
                    return LegacyArtworkMigration.RejectCorrupt
                }
                LegacyArtworkMigration.Migrated(destination.absolutePath)
            } finally {
                if (tempFile.exists()) tempFile.delete()
            }
        } catch (_: Exception) {
            LegacyArtworkMigration.RejectCorrupt
        }
    }

    private fun copyBounded(source: File, target: File, maxBytes: Long): Boolean {
        var total = 0L
        val buffer = ByteArray(16 * 1024)
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read.toLong()
                    if (total > maxBytes) return false
                    output.write(buffer, 0, read)
                }
                output.fd.sync()
            }
        }
        return total > 0L
    }

    private fun isValidLegacyImageFile(file: File, ext: String): Boolean {
        val length = file.length()
        if (!file.isFile || length !in 8L..MAX_LEGACY_ARTWORK_BYTES) return false
        val header = ByteArray(8)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 3) return false
        val magicOk = when (ext) {
            "png" -> read >= 8 &&
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            "jpg", "jpeg" ->
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            else -> false
        }
        if (!magicOk) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val expectedMime = if (ext == "png") "image/png" else "image/jpeg"
        return bounds.outWidth > 0 &&
            bounds.outHeight > 0 &&
            (bounds.outMimeType == null || bounds.outMimeType == expectedMime)
    }

    private fun decodeLegacyStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        decodeStringArray(raw)?.let { return it.filter { item -> item.isNotBlank() } }
        val separator = if ('\n' in raw || "://" in raw) '\n' else ','
        return raw.split(separator).map(String::trim).filter { it.isNotEmpty() }
    }

    private fun mapLegacyBrowseParent(legacyParent: String?): String? {
        val raw = legacyParent?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return when {
            raw == "/all" -> "browse/library"
            raw == "/favourites" -> "browse/starred"
            raw == "/recent" -> "browse/history"
            raw == "/playlists" -> "browse/lists"
            raw.startsWith("/genre/") -> "browse/category/${raw.removePrefix("/genre/")}"
            raw.startsWith("/playlist/") -> raw
            raw.startsWith("browse/") -> raw
            else -> null
        }
    }

    private fun encodeStringArray(values: List<String>): String {
        val array = JSONArray()
        for (value in values) {
            array.put(value)
        }
        return array.toString()
    }

    private fun writeStringArray(key: String, values: List<String>) {
        writeString(key, encodeStringArray(values))
    }

    private fun normalizeRemoteLinks(values: List<String>): List<String> =
        values.map { it.trim() }.filter { it.isNotEmpty() }

    private fun normalizeHistory(values: List<String>): List<String> =
        values.distinct().take(MAX_HISTORY)

    // Callers hold operationLock through both persistence and publication.
    private fun persistStarred(values: Set<String>) {
        val snapshot = values.toSet()
        preferences.edit().putStringSet(KEY_STARRED, snapshot.toSet()).apply()
        mutableStarredFlow.value = snapshot
    }

    private fun storedPlayMode(): QueuePlayMode? =
        QueuePlayMode.fromStorage(readString(KEY_PLAY_MODE))

    private fun customArtworkKey(channelId: String): String = "custom_art_$channelId"

    private fun listeningTimeKey(channelId: String): String = "listen_ms_$channelId"

    private fun customArtworkEditor(
        channelId: String,
        path: String?
    ): SharedPreferences.Editor {
        val editor = preferences.edit()
        val key = customArtworkKey(channelId)
        if (path.isNullOrBlank()) {
            editor.remove(key)
        } else {
            editor.putString(key, path)
        }
        return editor
    }

    companion object {
        const val PREFS_NAME: String = "streaming_radio_prefs"
        private const val LEGACY_PREFS_NAME: String = "twinsen_radio"
        private const val KEY_LEGACY_MIGRATED: String = "legacy_v49_migrated"
        private val MAX_LEGACY_ARTWORK_BYTES: Long = ArtworkAccessPolicy.ARTWORK_BYTE_LIMIT.toLong()
        const val MAX_HISTORY: Int = 25

        const val KEY_ONLINE_ARTWORK: String = "online_artwork_enabled"
        const val KEY_ARTWORK_TRANSITIONS: String = "artwork_transitions_enabled"
        const val KEY_SHOW_RELEASE_YEAR: String = "show_release_year"
        const val KEY_SHOW_AUDIO_QUALITY: String = "show_audio_quality"
        const val KEY_BUFFER_TIER: String = "stream_buffer_tier"
        const val KEY_REMOTE_PLAYLISTS: String = "remote_playlist_urls"
        const val KEY_STARRED: String = "starred_station_ids"
        const val KEY_HISTORY: String = "recent_station_ids"
        const val KEY_PLAY_MODE = "play_mode"
        const val KEY_MOST_LISTENED_ENABLED = "most_listened_mode_enabled"
        const val KEY_PRESET_ORDER: String = "preset_order"
        const val KEY_ACTIVE_BROWSE: String = "active_browse_parent"
        const val KEY_CATALOG_SORT: String = "catalog_sort_mode"
        const val KEY_APPEARANCE_THEME: String = "appearance_theme"

        private val migrationLock = Any()
        private val operationLock = Any()
        private val mutableStarredFlow = MutableStateFlow<Set<String>>(emptySet())

        val starredFlow: StateFlow<Set<String>> = mutableStarredFlow.asStateFlow()

        fun isOnlineArtworkEnabled(context: Context): Boolean =
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ONLINE_ARTWORK, true)
            } catch (_: ClassCastException) {
                true
            }
    }
}
