package com.impostorlabs.streamingradio.data

import java.net.URI

/** Playlist captions use only the address host and decoded path. */
object PlaylistNames {
    private const val MIDDLE_ELLIPSIS = "…"

    /** Credentials, query parameters, and fragments never become caption components. */
    fun fromUrl(url: String, fallback: String): String = fromUrl(url, fallback, "/")

    private fun fromUrl(url: String, fallback: String, separator: String): String {
        val sourceAddress = runCatching { URI(url.trim()) }.getOrNull() ?: return fallback
        val sourceHost = sourceAddress.host?.takeIf { it.isNotBlank() } ?: return fallback
        val hostCaption = sanitize(sourceHost)
        val pathCaption = sanitize(sourceAddress.path.orEmpty().trim('/'))

        return when {
            pathCaption.isBlank() -> boundedHost(hostCaption)
            else -> boundedPath(hostCaption, pathCaption, separator)
        }
    }

    /** Refresh generated captions while retaining custom names exactly as stored. */
    fun normalizeStoredName(name: String, url: String, fallback: String): String {
        val storedCaption = name.trim()
        if (storedCaption.isEmpty()) return fromUrl(url, fallback)

        val sourceHost = runCatching { URI(url.trim()).host }.getOrNull() ?: return name
        val previousCaption = fromUrl(url, "", " / ")
        val matchesGeneratedCaption =
            storedCaption.equals(sourceHost, ignoreCase = true) || storedCaption == previousCaption

        return if (matchesGeneratedCaption) fromUrl(url, fallback) else name
    }

    private fun boundedHost(host: String): String {
        if (host.length <= CatalogLimits.MAX_NAME) return host
        return host.take(CatalogLimits.MAX_NAME - MIDDLE_ELLIPSIS.length) + MIDDLE_ELLIPSIS
    }

    private fun boundedPath(host: String, path: String, separator: String): String {
        val hostCaption = host + separator
        val completeCaption = hostCaption + path
        if (completeCaption.length <= CatalogLimits.MAX_NAME) return completeCaption

        val pathCapacity = CatalogLimits.MAX_NAME - hostCaption.length
        val fileCaption = path.substringAfterLast('/')

        if (pathCapacity <= 1) {
            val fileCapacity = minOf(fileCaption.length, CatalogLimits.MAX_NAME - 2)
            val hostCapacity = CatalogLimits.MAX_NAME - MIDDLE_ELLIPSIS.length - fileCapacity
            return host.take(hostCapacity) + MIDDLE_ELLIPSIS + fileCaption.takeLast(fileCapacity)
        }

        val visiblePathCapacity = pathCapacity - MIDDLE_ELLIPSIS.length
        if (fileCaption.length >= visiblePathCapacity) {
            return hostCaption + MIDDLE_ELLIPSIS + fileCaption.takeLast(visiblePathCapacity)
        }

        val directoryCaption = path.dropLast(fileCaption.length).trimEnd('/')
        val directoryCapacity = visiblePathCapacity - fileCaption.length
        return hostCaption + directoryCaption.take(directoryCapacity) + MIDDLE_ELLIPSIS + fileCaption
    }

    /** Decoded control characters occupy a visible replacement character. */
    private fun sanitize(value: String): String = buildString(value.length) {
        for (captionCharacter in value) {
            append(
                when {
                    captionCharacter.isISOControl() -> '\uFFFD'
                    else -> captionCharacter
                }
            )
        }
    }
}
