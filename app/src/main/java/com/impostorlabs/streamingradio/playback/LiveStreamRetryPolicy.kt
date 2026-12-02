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

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import java.io.FileNotFoundException
import java.util.IdentityHashMap

/**
 * Retries transient online stream failures with bounded delays.
 *
 * Permanent failures and known offline conditions stop the current loader retry;
 * the caller coordinates recovery.
 */
@OptIn(UnstableApi::class)
class LiveStreamRetryPolicy(
    private val isKnownOffline: () -> Boolean = { false }
) : DefaultLoadErrorHandlingPolicy() {

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = Int.MAX_VALUE

    override fun getRetryDelayMsFor(
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
    ): Long {
        if (isPermanentStreamFailure(loadErrorInfo.exception)) {
            return C.TIME_UNSET
        }
        if (isKnownOffline()) {
            return C.TIME_UNSET
        }
        return retryDelayMs(loadErrorInfo.errorCount)
    }

    private fun retryDelayMs(errorCount: Int): Long = when {
        errorCount <= 1 -> 500L
        errorCount == 2 -> 1_000L
        errorCount == 3 -> 2_000L
        errorCount == 4 -> 4_000L
        errorCount == 5 -> 8_000L
        else -> 10_000L
    }
}

/**
 * Inspects the failure and its causes without recursion or throwable equality.
 *
 * Traversal state belongs to this invocation, and suppressed exceptions are
 * excluded. Exceptions raised by a custom cause accessor propagate to the caller.
 */
@OptIn(UnstableApi::class)
internal fun isPermanentStreamFailure(error: Throwable): Boolean {
    val visited = IdentityHashMap<Throwable, Boolean>()
    var current: Throwable? = error

    while (current != null) {
        if (visited.put(current, true) != null) {
            return false
        }

        val permanent = when (current) {
            is HttpDataSource.InvalidResponseCodeException -> {
                val responseCode = current.responseCode
                responseCode in 400..499 && responseCode != 408 && responseCode != 429
            }
            is ParserException,
            is FileNotFoundException,
            is HttpDataSource.CleartextNotPermittedException,
            is Loader.UnexpectedLoaderException -> true
            else -> false
        }

        if (permanent) {
            return true
        }
        current = current.cause
    }

    return false
}
