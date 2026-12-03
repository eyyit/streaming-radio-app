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

import com.impostorlabs.streamingradio.net.SafeHttp
import com.impostorlabs.streamingradio.playback.ArtworkWorkScheduler
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object DirectoryLookupClient {
    private const val MAX_ENDPOINT_ATTEMPTS: Int = 3
    private const val MAX_RESPONSE_BYTES: Int = 1_048_576

    data class DirectoryLogo(
        val url: String,
        val name: String,
        val stream: String,
        val votes: Int
    )

    sealed class LogoSearchOutcome {
        data class Success(
            val logos: List<DirectoryLogo>
        ) : LogoSearchOutcome()

        object Failure : LogoSearchOutcome()
    }

    suspend fun searchArtwork(
        query: String,
        limit: Int = 80,
        timeoutMs: Int = 8_000
    ): LogoSearchOutcome = withContext(ArtworkWorkScheduler.dispatcher) {
        currentCoroutineContext().ensureActive()

        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            return@withContext LogoSearchOutcome.Success(emptyList())
        }

        val searchPath = buildSearchPath(trimmedQuery, limit.coerceIn(1, 200))
        val endpoints = endpointSnapshot()

        for (origin in endpoints) {
            currentCoroutineContext().ensureActive()

            val logos = try {
                val payload = SafeHttp.getText(
                    url = origin + searchPath,
                    maxBytes = MAX_RESPONSE_BYTES,
                    userAgent = StationCatalog.HTTP_AGENT,
                    timeoutMs = timeoutMs
                )
                parseArtwork(payload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }

            currentCoroutineContext().ensureActive()

            if (logos != null) {
                return@withContext LogoSearchOutcome.Success(logos)
            }
        }

        LogoSearchOutcome.Failure
    }

    internal fun parseArtwork(payload: String): List<DirectoryLogo> {
        val records = JSONArray(payload)
        val seenImages = HashSet<String>()
        val logos = ArrayList<DirectoryLogo>()

        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            val imageUrl = httpUrlOrNull(record.optString("favicon")) ?: continue

            // Reserve the image before validating the remaining station fields.
            if (!seenImages.add(imageUrl)) {
                continue
            }

            val candidate = parseStation(record, imageUrl) ?: continue
            logos.add(candidate)
        }

        return logos
    }

    internal fun endpointSnapshot(): List<String> =
        listOf(
            "https://all.api.radio-browser.info",
            "https://de1.api.radio-browser.info",
            "https://de2.api.radio-browser.info"
        ).distinct().take(MAX_ENDPOINT_ATTEMPTS)

    private fun buildSearchPath(query: String, limit: Int): String {
        val parameters = listOf(
            "name" to query,
            "limit" to limit.toString(),
            "hidebroken" to "true",
            "order" to "votes",
            "reverse" to "true"
        )
        return parameters.joinToString(
            separator = "&",
            prefix = "/json/stations/search?"
        ) { (name, value) ->
            "$name=${URLEncoder.encode(value, "UTF-8")}"
        }
    }

    private fun parseStation(record: JSONObject, imageUrl: String): DirectoryLogo? {
        val name = record.optString("name").trim()
        if (name.isEmpty()) {
            return null
        }

        val resolvedStream = record.optString("url_resolved").trim()
        val stream = if (resolvedStream.isEmpty()) {
            record.optString("url").trim()
        } else {
            resolvedStream
        }

        if (httpUrlOrNull(stream) == null) {
            return null
        }

        return DirectoryLogo(
            url = imageUrl,
            name = name,
            stream = stream,
            votes = record.optInt("votes", 0).coerceAtLeast(0)
        )
    }
}
