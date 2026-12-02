package com.impostorlabs.streamingradio.data

import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

object StreamHealthProbe {
    enum class ProbeStatus {
        OK,
        HTTP_ERROR,
        FAILED
    }

    data class ProbeOutcome(val result: ProbeStatus, val detail: String)

    /**
     * A health check samples a stream; it does not download or decode it.
     *
     * Eight seconds cover connection setup, redirects and inspection together.
     * A 1 KiB prefix identifies common playlists and server error documents
     * without consuming an unbounded live feed. Five redirects accommodate
     * ordinary station/CDN routing while stopping cycles.
     */
    private data class InspectionPolicy(
        val durationMillis: Long = 8_000L,
        val prefixBytes: Int = 1_024,
        val redirectAllowance: Int = 5
    )

    private val policy = InspectionPolicy()
    private val redirectCodes = setOf(301, 302, 303, 307, 308)
    private val playlistMediaTypes = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
        "application/mpegurl",
        "application/pls+xml",
        "application/x-scpls",
        "audio/x-scpls"
    )

    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "stream-probe-deadline").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }

    private sealed interface TransportFinding {
        data class ContentAvailable(
            val isPlaylist: Boolean,
            val kilobitsPerSecond: Int?
        ) : TransportFinding

        data class ServerRejection(val code: Int) : TransportFinding
        data class UnhandledResponse(val code: Int) : TransportFinding
        data class InspectionStopped(val cause: StopCause) : TransportFinding
    }

    private enum class StopCause {
        REDIRECT_ALLOWANCE_EXHAUSTED,
        REDIRECT_DESTINATION_ABSENT,
        DOCUMENT_MEDIA_TYPE,
        DOCUMENT_PREFIX,
        UNRECOGNIZED_TEXT,
        EMPTY_CONTENT,
        DEADLINE_REACHED,
        TRANSPORT_UNREADABLE
    }

    /**
     * Owns the total time allowance and the connection the watchdog may close.
     * Socket timeouts alone would restart their allowance on successive reads.
     */
    private class InspectionWindow(private val limits: InspectionPolicy) {
        private val endsAt =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.durationMillis)
        private val attachedConnection = AtomicReference<HttpURLConnection?>(null)
        private val watchdogFired = AtomicBoolean(false)
        private val watchdogTask = watchdogExecutor.schedule(
            Runnable {
                watchdogFired.set(true)
                releaseConnection(attachedConnection.get())
            },
            limits.durationMillis,
            TimeUnit.MILLISECONDS
        )

        fun socketTimeoutMillis(): Int {
            val availableNanos = endsAt - System.nanoTime()
            if (availableNanos <= 0L) throw SocketTimeoutException()
            return ((availableNanos + 999_999L) / 1_000_000L)
                .coerceIn(1L, limits.durationMillis)
                .toInt()
        }

        fun hasExpired(): Boolean =
            watchdogFired.get() || System.nanoTime() >= endsAt

        fun attach(connection: HttpURLConnection) {
            attachedConnection.set(connection)
        }

        fun detach(connection: HttpURLConnection) {
            attachedConnection.compareAndSet(connection, null)
            releaseConnection(connection)
        }

        fun finish() {
            watchdogTask.cancel(false)
            releaseConnection(attachedConnection.getAndSet(null))
        }
    }

    suspend fun check(url: String): ProbeOutcome = check(url) { address ->
        SafeHttp.checkedUrl(address, allowHttp = true)
            .openConnection() as HttpURLConnection
    }

    internal suspend fun check(
        url: String,
        openConnection: (String) -> HttpURLConnection
    ): ProbeOutcome {
        val callerContext = currentCoroutineContext()
        return runInterruptible(Dispatchers.IO) {
            explain(collectFinding(url, openConnection, callerContext))
        }
    }

    private fun collectFinding(
        address: String,
        connect: (String) -> HttpURLConnection,
        callerContext: CoroutineContext
    ): TransportFinding {
        val window = InspectionWindow(policy)
        try {
            return inspectTransport(address, connect, callerContext, window)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            callerContext.ensureActive()
            val cause = if (window.hasExpired()) {
                StopCause.DEADLINE_REACHED
            } else {
                StopCause.TRANSPORT_UNREADABLE
            }
            return TransportFinding.InspectionStopped(cause)
        } finally {
            window.finish()
        }
    }

    private fun inspectTransport(
        address: String,
        connect: (String) -> HttpURLConnection,
        callerContext: CoroutineContext,
        window: InspectionWindow
    ): TransportFinding {
        var destination = SafeHttp.checkedUrl(address, allowHttp = true)
        var redirectsLeft = policy.redirectAllowance

        while (true) {
            callerContext.ensureActive()
            val socketTimeout = window.socketTimeoutMillis()
            val channel = connect(destination.toExternalForm())
            window.attach(channel)

            try {
                callerContext.ensureActive()
                window.socketTimeoutMillis()
                prepareConnection(channel, socketTimeout)

                val response = channel.responseCode
                callerContext.ensureActive()
                window.socketTimeoutMillis()

                when {
                    response in redirectCodes -> {
                        if (redirectsLeft == 0) {
                            return TransportFinding.InspectionStopped(
                                StopCause.REDIRECT_ALLOWANCE_EXHAUSTED
                            )
                        }
                        redirectsLeft--
                        val nextAddress = channel.getHeaderField("Location")
                            ?: return TransportFinding.InspectionStopped(
                                StopCause.REDIRECT_DESTINATION_ABSENT
                            )
                        destination = SafeHttp.redirectTarget(
                            destination,
                            nextAddress,
                            allowHttp = true
                        )
                    }

                    response >= 400 ->
                        return TransportFinding.ServerRejection(response)

                    response !in 200..299 ->
                        return TransportFinding.UnhandledResponse(response)

                    else ->
                        return inspectContent(channel, callerContext, window)
                }
            } finally {
                window.detach(channel)
            }
        }
    }

    private fun prepareConnection(channel: HttpURLConnection, socketTimeout: Int) {
        channel.requestMethod = "GET"
        channel.connectTimeout = socketTimeout
        channel.readTimeout = socketTimeout
        channel.instanceFollowRedirects = false
        channel.useCaches = false
        channel.setRequestProperty("User-Agent", StationCatalog.HTTP_AGENT)
        channel.setRequestProperty("Icy-MetaData", "0")
        channel.setRequestProperty("Accept-Encoding", "identity")
    }

    private fun inspectContent(
        channel: HttpURLConnection,
        callerContext: CoroutineContext,
        window: InspectionWindow
    ): TransportFinding {
        val mediaType = channel.contentType.orEmpty()
            .substringBefore(';')
            .trim()
            .lowercase(Locale.ROOT)
        val playlistDeclared = mediaType in playlistMediaTypes

        if (declaresDocument(mediaType, playlistDeclared)) {
            return TransportFinding.InspectionStopped(StopCause.DOCUMENT_MEDIA_TYPE)
        }

        val sample = readPrefix(channel, callerContext, window)
        if (sample.isEmpty()) {
            return TransportFinding.InspectionStopped(StopCause.EMPTY_CONTENT)
        }

        val leadingText = sample.toString(Charsets.UTF_8)
            .trimStart { it.isWhitespace() || it == '\uFEFF' }
            .lowercase(Locale.ROOT)
        val playlistDetected = resemblesPlaylist(leadingText)

        if (resemblesDocument(leadingText, playlistDeclared)) {
            return TransportFinding.InspectionStopped(StopCause.DOCUMENT_PREFIX)
        }
        if (mediaType.startsWith("text/") && !playlistDeclared && !playlistDetected) {
            return TransportFinding.InspectionStopped(StopCause.UNRECOGNIZED_TEXT)
        }

        callerContext.ensureActive()
        window.socketTimeoutMillis()

        val advertisedRate = channel.getHeaderField("icy-br")?.trim()?.toIntOrNull()
        val positiveRate = if (advertisedRate != null && advertisedRate > 0) {
            advertisedRate
        } else {
            null
        }
        return TransportFinding.ContentAvailable(
            isPlaylist = playlistDeclared || playlistDetected,
            kilobitsPerSecond = positiveRate
        )
    }

    private fun readPrefix(
        channel: HttpURLConnection,
        callerContext: CoroutineContext,
        window: InspectionWindow
    ): ByteArray {
        val sample = ByteArray(policy.prefixBytes)
        var filled = 0
        channel.readTimeout = window.socketTimeoutMillis()

        channel.inputStream.use { source ->
            while (filled < sample.size) {
                callerContext.ensureActive()
                channel.readTimeout = window.socketTimeoutMillis()
                val received = source.read(sample, filled, sample.size - filled)
                callerContext.ensureActive()
                window.socketTimeoutMillis()

                if (received < 0) break
                if (received > 0) filled += received
            }
        }
        return sample.copyOf(filled)
    }

    private fun declaresDocument(mediaType: String, playlistDeclared: Boolean): Boolean =
        when (mediaType) {
            "text/html", "application/xhtml+xml", "application/json", "text/json" -> true
            else -> mediaType.endsWith("+json") ||
                (!playlistDeclared && (
                    mediaType == "application/xml" ||
                        mediaType == "text/xml" ||
                        mediaType.endsWith("+xml")
                    ))
        }

    private fun resemblesPlaylist(text: String): Boolean =
        text.startsWith("#extm3u") ||
            text.startsWith("#extinf:") ||
            text.startsWith("[playlist]") ||
            httpUrlOrNull(text.lineSequence().firstOrNull()) != null

    private fun resemblesDocument(text: String, playlistDeclared: Boolean): Boolean =
        text.startsWith("<!doctype") ||
            text.startsWith("<html") ||
            text.startsWith("<head") ||
            text.startsWith("<body") ||
            (!playlistDeclared && text.startsWith("<?xml")) ||
            text.startsWith('{') ||
            (text.startsWith('[') && !text.startsWith("[playlist]"))

    private fun explain(finding: TransportFinding): ProbeOutcome = when (finding) {
        is TransportFinding.ContentAvailable -> {
            val description = if (finding.isPlaylist) {
                "Playable stream playlist"
            } else {
                "Audio stream available"
            }
            val rate = finding.kilobitsPerSecond
            ProbeOutcome(
                ProbeStatus.OK,
                if (rate == null) description else "$description · $rate kbps"
            )
        }

        is TransportFinding.ServerRejection -> {
            val reason = when (finding.code) {
                400 -> "Invalid request"
                401 -> "Authentication required"
                403 -> "Access forbidden"
                404 -> "Stream not found"
                408 -> "Request timed out"
                410 -> "Stream no longer available"
                429 -> "Too many requests"
                in 500..599 -> "Server error"
                else -> "Stream request failed"
            }
            ProbeOutcome(ProbeStatus.HTTP_ERROR, "HTTP ${finding.code} ($reason)")
        }

        is TransportFinding.UnhandledResponse ->
            ProbeOutcome(ProbeStatus.FAILED, "Unexpected HTTP response: ${finding.code}")

        is TransportFinding.InspectionStopped -> {
            val description = when (finding.cause) {
                StopCause.REDIRECT_ALLOWANCE_EXHAUSTED -> "Too many stream redirects"
                StopCause.REDIRECT_DESTINATION_ABSENT -> "Stream redirect has no destination"
                StopCause.DOCUMENT_MEDIA_TYPE ->
                    "The server returned a document instead of audio"
                StopCause.DOCUMENT_PREFIX ->
                    "The response contains a page instead of audio"
                StopCause.UNRECOGNIZED_TEXT ->
                    "The response contains text instead of audio"
                StopCause.EMPTY_CONTENT -> "The stream returned no data"
                StopCause.DEADLINE_REACHED -> "Stream probe timed out"
                StopCause.TRANSPORT_UNREADABLE -> "Unable to read this stream"
            }
            ProbeOutcome(ProbeStatus.FAILED, description)
        }
    }

    private fun releaseConnection(channel: HttpURLConnection?) {
        try {
            channel?.disconnect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // The transport finding takes precedence over a cleanup I/O failure.
        } catch (_: RuntimeException) {
            // The watchdog and request owner may both release the same channel.
        }
    }
}
