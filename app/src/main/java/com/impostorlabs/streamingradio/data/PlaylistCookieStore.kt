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
import java.net.URI
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bounded, strictly same-HTTPS-origin RFC 6265 cookie jar for remote M3U
 * playlist fetches. Stored in a dedicated preferences file excluded from
 * Android Auto Backup so devices never share session cookies across restores.
 */
internal class PlaylistCookieStore(
    context: Context,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class StoredCookie(
        val name: String,
        val value: String,
        val path: String,
        val expiresAtEpochMs: Long?
    )

    private val lock = Any()
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val sessionCookies = LinkedHashMap<String, MutableList<StoredCookie>>()

    fun cookieHeaderFor(url: URL): String? = cookieHeaderFor(url.toExternalForm())

    fun cookieHeaderFor(rawUrl: String): String? {
        val target = parseHttpsOriginAndPath(rawUrl) ?: return null
        val now = clockMs()
        synchronized(lock) {
            val persistent = loadPersistentLocked(target.originKey)
            val livePersistent = persistent.filter { !isExpired(it, now) }
            if (livePersistent.size != persistent.size) {
                savePersistentLocked(target.originKey, livePersistent)
            }
            val session = sessionCookies[target.originKey].orEmpty()
            val merged = LinkedHashMap<Pair<String, String>, StoredCookie>()
            for (cookie in livePersistent) {
                merged[cookie.name to cookie.path] = cookie
            }
            for (cookie in session) {
                merged[cookie.name to cookie.path] = cookie
            }
            val matching = merged.values
                .filter { pathMatches(target.path, it.path) }
                .sortedByDescending { it.path.length }
            if (matching.isEmpty()) return null
            return matching.joinToString("; ") { "${it.name}=${it.value}" }
        }
    }

    fun storeFromHeaders(url: URL, setCookieHeaders: List<String>) {
        storeFromHeaders(url.toExternalForm(), setCookieHeaders)
    }

    fun storeFromHeaders(rawUrl: String, setCookieHeaders: List<String>) {
        if (setCookieHeaders.isEmpty()) return
        val target = parseHttpsOriginAndPath(rawUrl) ?: return
        val now = clockMs()
        synchronized(lock) {
            val persistent = loadPersistentLocked(target.originKey)
                .filter { !isExpired(it, now) }
                .toMutableList()
            val session = sessionCookies[target.originKey]?.toMutableList() ?: mutableListOf()
            var persistentChanged = false

            for (rawHeader in setCookieHeaders) {
                val parsed = parseSetCookie(rawHeader, target, now) ?: continue
                val key = parsed.cookie.name to parsed.cookie.path
                val removedPersistent = persistent.removeAll { (it.name to it.path) == key }
                session.removeAll { (it.name to it.path) == key }
                if (removedPersistent) persistentChanged = true
                if (parsed.delete) continue

                if (parsed.cookie.expiresAtEpochMs != null) {
                    persistent.add(parsed.cookie)
                    while (persistent.size > MAX_COOKIES_PER_ORIGIN) {
                        persistent.removeAt(0)
                    }
                    persistentChanged = true
                } else {
                    session.add(parsed.cookie)
                    while (session.size > MAX_COOKIES_PER_ORIGIN) {
                        session.removeAt(0)
                    }
                }
            }

            if (session.isEmpty()) {
                sessionCookies.remove(target.originKey)
            } else {
                sessionCookies[target.originKey] = session
            }
            if (persistentChanged) {
                savePersistentLocked(target.originKey, persistent)
                enforceOriginCapLocked()
            }
        }
    }

    fun pruneUnusedOrigins(activePlaylistUrls: Collection<String>) {
        val activeOrigins = activePlaylistUrls.mapNotNullTo(HashSet()) {
            parseHttpsOriginAndPath(it)?.originKey
        }
        synchronized(lock) {
            sessionCookies.keys.retainAll(activeOrigins)
            val staleKeys = prefs.all.keys.filter { it !in activeOrigins }
            if (staleKeys.isNotEmpty()) {
                val editor = prefs.edit()
                staleKeys.forEach(editor::remove)
                editor.apply()
            }
        }
    }

    private data class OriginTarget(
        val originKey: String,
        val host: String,
        val path: String
    )

    private data class ParsedSetCookie(
        val cookie: StoredCookie,
        val delete: Boolean
    )

    private fun parseHttpsOriginAndPath(rawUrl: String): OriginTarget? {
        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        if (port !in 1..65535) return null
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        return OriginTarget(
            originKey = "$host:$port",
            host = host,
            path = path
        )
    }

    private fun parseSetCookie(
        header: String,
        target: OriginTarget,
        nowMs: Long
    ): ParsedSetCookie? {
        if (header.length > MAX_HEADER_CHARS) return null
        val parts = header.split(';')
        val nameValue = parts.firstOrNull()?.trim() ?: return null
        val eq = nameValue.indexOf('=')
        if (eq <= 0) return null
        val name = nameValue.substring(0, eq).trim()
        val value = nameValue.substring(eq + 1).trim()
        if (name.isEmpty() || name.length + value.length > MAX_COOKIE_PAIR_CHARS) return null
        if (name.any { it.isWhitespace() || it.isISOControl() || it == ';' || it == '=' }) return null
        if (value.any { it.isISOControl() || it == ';' }) return null

        var path: String? = null
        var maxAgeSeconds: Long? = null
        var expiresAtEpochMs: Long? = null

        for (index in 1 until parts.size) {
            val attr = parts[index].trim()
            if (attr.isEmpty()) continue
            val attrEq = attr.indexOf('=')
            val attrName = (if (attrEq < 0) attr else attr.substring(0, attrEq))
                .trim()
                .lowercase(Locale.ROOT)
            val attrValue = if (attrEq < 0) "" else attr.substring(attrEq + 1).trim()

            when (attrName) {
                "domain" -> {
                    val normalizedDomain = attrValue.trimStart('.').lowercase(Locale.ROOT)
                    if (normalizedDomain.isNotEmpty() && normalizedDomain != target.host) {
                        // Reject cross-host or parent-domain cookies; keep strict host-only scope.
                        return null
                    }
                }
                "path" -> {
                    if (attrValue.startsWith("/") && attrValue.length <= MAX_PATH_CHARS) {
                        path = attrValue
                    }
                }
                "max-age" -> {
                    attrValue.toLongOrNull()?.let { maxAgeSeconds = it }
                }
                "expires" -> {
                    parseHttpDate(attrValue)?.let { expiresAtEpochMs = it }
                }
            }
        }

        val effectivePath = path ?: defaultCookiePath(target.path)
        val delete: Boolean
        val effectiveExpires: Long?
        when {
            maxAgeSeconds != null -> {
                if (maxAgeSeconds!! <= 0L) {
                    delete = true
                    effectiveExpires = nowMs
                } else {
                    delete = false
                    val boundedSeconds = maxAgeSeconds!!.coerceAtMost(MAX_TTL_SECONDS)
                    effectiveExpires = nowMs + boundedSeconds * 1_000L
                }
            }
            expiresAtEpochMs != null -> {
                delete = expiresAtEpochMs!! <= nowMs
                effectiveExpires = expiresAtEpochMs
            }
            else -> {
                delete = false
                effectiveExpires = null
            }
        }

        return ParsedSetCookie(
            cookie = StoredCookie(
                name = name,
                value = value,
                path = effectivePath,
                expiresAtEpochMs = effectiveExpires
            ),
            delete = delete
        )
    }

    private fun defaultCookiePath(requestPath: String): String {
        if (!requestPath.startsWith("/")) return "/"
        val lastSlash = requestPath.lastIndexOf('/')
        return if (lastSlash <= 0) "/" else requestPath.substring(0, lastSlash)
    }

    private fun pathMatches(requestPath: String, cookiePath: String): Boolean {
        if (requestPath == cookiePath) return true
        if (!requestPath.startsWith(cookiePath)) return false
        return cookiePath.endsWith("/") || requestPath.getOrNull(cookiePath.length) == '/'
    }

    private fun isExpired(cookie: StoredCookie, nowMs: Long): Boolean {
        val expires = cookie.expiresAtEpochMs ?: return false
        return expires <= nowMs
    }

    private fun parseHttpDate(value: String): Long? {
        if (value.isBlank()) return null
        return try {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun loadPersistentLocked(originKey: String): List<StoredCookie> {
        val raw = try {
            prefs.getString(originKey, null)
        } catch (_: ClassCastException) {
            null
        } ?: return emptyList()
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val cookies = ArrayList<StoredCookie>(minOf(array.length(), MAX_COOKIES_PER_ORIGIN))
        for (i in 0 until array.length()) {
            if (cookies.size >= MAX_COOKIES_PER_ORIGIN) break
            val obj = array.optJSONObject(i) ?: continue
            val name = obj.optString("name", "")
            val value = obj.optString("value", "")
            val path = obj.optString("path", "/")
            val expires = obj.optLong("expiresAtEpochMs", -1L).takeIf { it > 0L } ?: continue
            if (name.isBlank() || !path.startsWith("/")) continue
            cookies.add(StoredCookie(name, value, path, expires))
        }
        return cookies
    }

    private fun savePersistentLocked(originKey: String, cookies: List<StoredCookie>) {
        val editor = prefs.edit()
        if (cookies.isEmpty()) {
            editor.remove(originKey)
        } else {
            val array = JSONArray()
            for (cookie in cookies.takeLast(MAX_COOKIES_PER_ORIGIN)) {
                val expires = cookie.expiresAtEpochMs ?: continue
                array.put(
                    JSONObject()
                        .put("name", cookie.name)
                        .put("value", cookie.value)
                        .put("path", cookie.path)
                        .put("expiresAtEpochMs", expires)
                )
            }
            editor.putString(originKey, array.toString())
        }
        editor.apply()
    }

    private fun enforceOriginCapLocked() {
        val keys = prefs.all.keys
        if (keys.size <= MAX_STORED_ORIGINS) return
        val editor = prefs.edit()
        keys.sorted().take(keys.size - MAX_STORED_ORIGINS).forEach(editor::remove)
        editor.apply()
    }

    companion object {
        internal const val PREFS_NAME = "playlist_cookies"
        private const val MAX_COOKIES_PER_ORIGIN = 8
        private const val MAX_STORED_ORIGINS = 32
        private const val MAX_HEADER_CHARS = 4096
        private const val MAX_COOKIE_PAIR_CHARS = 2048
        private const val MAX_PATH_CHARS = 256
        private const val MAX_TTL_SECONDS = 365L * 24L * 60L * 60L
    }
}
