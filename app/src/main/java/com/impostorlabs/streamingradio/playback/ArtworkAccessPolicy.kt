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

package com.impostorlabs.streamingradio.playback

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal object ArtworkAccessPolicy {
    const val ARTWORK_BYTE_LIMIT: Int = 5242880
    const val DECODE_EDGE_LIMIT_PX: Int = 1024

    const val MAX_BYTES: Int = ARTWORK_BYTE_LIMIT
    const val MAX_DIMENSION: Int = DECODE_EDGE_LIMIT_PX

    enum class RouteKind(
        val segment: String,
        val directoryName: String,
        val cacheBacked: Boolean
    ) {
        TRACK("track", "track-art", true),
        STATION("station", "station-art", false),
        CUSTOM("custom", "custom-art", false),
        DRAWABLE("drawable", "drawable-art", true)
    }

    data class Address(
        val kind: RouteKind,
        val name: String
    ) {
        val usesStationLookup: Boolean
            get() = kind == RouteKind.STATION && isStationKey(name)

        val mimeType: String
            get() = when {
                kind == RouteKind.DRAWABLE -> "image/png"
                name.endsWith(".png", ignoreCase = true) -> "image/png"
                else -> "image/jpeg"
            }
    }

    fun key(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        val digits = "0123456789abcdef"
        val result = CharArray(digest.size * 2)

        for (index in digest.indices) {
            val unsignedByte = digest[index].toInt() and 0xff
            result[index * 2] = digits[unsignedByte ushr 4]
            result[index * 2 + 1] = digits[unsignedByte and 0x0f]
        }

        return String(result)
    }

    fun route(
        raw: String,
        authority: String
    ): Pair<String, String>? {
        val address = parseAddress(raw, authority) ?: return null
        return address.kind.segment to address.name
    }

    fun parseAddress(
        raw: String,
        authority: String
    ): Address? {
        val uri = parseUri(raw) ?: return null
        if (
            uri.scheme != "content" ||
            uri.rawAuthority != authority ||
            uri.rawFragment != null
        ) {
            return null
        }

        val path = uri.rawPath ?: return null
        if (!path.startsWith('/')) {
            return null
        }

        val separator = path.indexOf('/', startIndex = 1)
        if (separator <= 1 || separator == path.lastIndex) {
            return null
        }
        if (path.indexOf('/', startIndex = separator + 1) >= 0) {
            return null
        }

        val segment = path.substring(1, separator)
        val kind = RouteKind.entries.firstOrNull { it.segment == segment }
            ?: return null
        val name = path.substring(separator + 1)

        if (!isValidName(kind, name) || !isValidQuery(kind, uri.rawQuery)) {
            return null
        }

        return Address(kind, name)
    }

    fun contentAddress(
        authority: String,
        address: Address,
        versions: Map<String, Long> = emptyMap()
    ): String {
        require(isValidName(address.kind, address.name)) {
            "Unsupported artwork name"
        }

        val result = buildString {
            append("content://")
            append(authority)
            append('/')
            append(address.kind.segment)
            append('/')
            append(address.name)

            var firstVersion = true
            for ((versionKey, value) in versions) {
                require(isAllowedVersionKey(address.kind, versionKey) && value >= 0L) {
                    "Unsupported artwork version"
                }

                append(if (firstVersion) '?' else '&')
                append(versionKey)
                append('=')
                append(value)
                firstVersion = false
            }
        }

        require(parseAddress(result, authority) == address) {
            "Unsupported artwork URI"
        }
        return result
    }

    fun allowedFile(
        file: File,
        roots: List<File>
    ): File? = runCatching {
        val candidate = file.canonicalFile
        if (!candidate.isFile) {
            return@runCatching null
        }
        if (candidate.length() !in 1L..ARTWORK_BYTE_LIMIT.toLong()) {
            return@runCatching null
        }
        if (!hasImageExtension(candidate.name)) {
            return@runCatching null
        }

        val candidatePath = candidate.toPath()
        val contained = roots.any { root ->
            val rootPath = root.canonicalFile.toPath()
            candidatePath != rootPath && candidatePath.startsWith(rootPath)
        }

        if (contained) candidate else null
    }.getOrNull()

    fun httpsSource(raw: String): Boolean {
        if (raw.length > 4096) {
            return false
        }

        val uri = parseUri(raw) ?: return false
        return uri.scheme == "https" &&
            !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null &&
            uri.rawFragment == null
    }

    fun sampleSize(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_DIMENSION
    ): Int? {
        if (width <= 0 || height <= 0 || maxDimension <= 0) {
            return null
        }

        val largestDimension = maxOf(width, height).toLong()
        val maximum = maxDimension.toLong()
        var factor = 1L

        while ((largestDimension + factor - 1L) / factor > maximum) {
            factor *= 2L
        }

        // Preserve the specified Int representation when the factor is 2^31.
        return factor.toInt()
    }

    fun readBounded(
        input: InputStream
    ): ByteArray? {
        val buffer = ByteArray(8192)
        val output = ByteArrayOutputStream(8192)

        while (true) {
            val count = input.read(buffer)
            if (count < 0) {
                return output.toByteArray()
            }
            if (count == 0) {
                continue
            }
            if (count > ARTWORK_BYTE_LIMIT - output.size()) {
                return null
            }

            output.write(buffer, 0, count)
        }
    }

    private fun parseUri(raw: String): URI? = try {
        URI(raw)
    } catch (_: URISyntaxException) {
        null
    }

    private fun isValidName(kind: RouteKind, name: String): Boolean = when (kind) {
        RouteKind.TRACK, RouteKind.CUSTOM -> isImageFilename(name)
        RouteKind.STATION -> isImageFilename(name) || isStationKey(name)
        RouteKind.DRAWABLE -> isDrawableName(name)
    }

    private fun isImageFilename(name: String): Boolean {
        if (name.length !in 1..192 || !isAsciiLetterOrDigit(name[0])) {
            return false
        }
        if (!name.all { isAsciiLetterOrDigit(it) || it == '.' || it == '_' || it == '-' }) {
            return false
        }
        return hasImageExtension(name)
    }

    private fun isAsciiLetterOrDigit(character: Char): Boolean =
        character in 'A'..'Z' ||
            character in 'a'..'z' ||
            character in '0'..'9'

    private fun hasImageExtension(name: String): Boolean {
        val extension = name.substringAfterLast('.', missingDelimiterValue = "")
        return extension.equals("png", ignoreCase = true) ||
            extension.equals("jpg", ignoreCase = true) ||
            extension.equals("jpeg", ignoreCase = true)
    }

    private fun isStationKey(name: String): Boolean =
        name.length == 64 && name.all { it in 'a'..'f' || it in '0'..'9' }

    private fun isDrawableName(name: String): Boolean =
        name.length in 1..128 &&
            name[0] in 'a'..'z' &&
            name.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }

    private fun isAllowedVersionKey(kind: RouteKind, key: String): Boolean =
        key == "m" || key == "s" || (key == "v" && kind == RouteKind.STATION)

    private fun isValidQuery(kind: RouteKind, query: String?): Boolean {
        if (query == null) {
            return true
        }
        if (query.isEmpty()) {
            return false
        }

        val seenKeys = mutableSetOf<String>()
        var parameterStart = 0

        while (parameterStart < query.length) {
            val ampersand = query.indexOf('&', startIndex = parameterStart)
            val parameterEnd = if (ampersand < 0) query.length else ampersand
            val parameter = query.substring(parameterStart, parameterEnd)
            val equalsSign = parameter.indexOf('=')

            if (equalsSign <= 0) {
                return false
            }

            val key = parameter.substring(0, equalsSign)
            if (!isAllowedVersionKey(kind, key) || !seenKeys.add(key)) {
                return false
            }

            val value = parameter.substring(equalsSign + 1)
            if (
                value.isEmpty() ||
                !value.all { it in '0'..'9' } ||
                value.toLongOrNull() == null
            ) {
                return false
            }

            if (ampersand < 0) {
                return true
            }

            parameterStart = ampersand + 1
        }

        // Reaching the end after an ampersand means an empty final parameter.
        return false
    }
}
