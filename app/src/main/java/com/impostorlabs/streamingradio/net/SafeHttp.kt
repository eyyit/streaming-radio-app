package com.impostorlabs.streamingradio.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Applies request limits and validates each destination before opening it.
 *
 * These are blocking APIs. Coroutine callers should use runInterruptible so
 * cancellation interrupts the calling thread and disconnects its transport.
 */
object SafeHttp {
    class HttpStatusException(val statusCode: Int, val retryAfterSeconds: Long? = null) :
        IOException("HTTP $statusCode")

    private const val REDIRECT_ALLOWANCE = 5
    private const val ADDRESS_CHARACTER_LIMIT = 8192
    private const val COPY_BUFFER_BYTES = 8192
    private const val CANCELLATION_POLL_MILLIS = 50L
    private const val DISCONNECT_POOL_MAX_THREADS = 4
    private const val DISCONNECT_KEEP_ALIVE_SECONDS = 30L
    private val redirectCodes = setOf(301, 302, 303, 307, 308)
    private val disconnectThreadCounter = AtomicInteger(1)
    private val watchdogScheduler = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "safe-http-watchdog").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        setContinueExistingPeriodicTasksAfterShutdownPolicy(false)
    }
    private val disconnectPool = ThreadPoolExecutor(
        DISCONNECT_POOL_MAX_THREADS,
        DISCONNECT_POOL_MAX_THREADS,
        DISCONNECT_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { work ->
        Thread(work, "safe-http-disconnect-${disconnectThreadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private enum class StopReason {
        DEADLINE,
        INTERRUPTED
    }

    /**
     * One window covers every connection in a redirect chain.
     *
     * The watchdog runs independently of responseCode and InputStream.read:
     * checking time only between those calls cannot stop trickling headers.
     * Disconnects are dispatched to a bounded daemon pool so a slow transport's
     * disconnect cannot delay watchdogs belonging to unrelated calls.
     */
    private class RequestWindow(durationMillis: Int) : AutoCloseable {
        private val owner = Thread.currentThread()
        private val endsAt =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMillis.toLong())
        private val activeConnection = AtomicReference<HttpURLConnection?>()
        private val stopped = AtomicReference<StopReason?>()
        private val deadlineTask = watchdogScheduler.schedule(
            { stop(StopReason.DEADLINE) },
            (endsAt - System.nanoTime()).coerceAtLeast(0L),
            TimeUnit.NANOSECONDS
        )
        private val cancellationTask = watchdogScheduler.scheduleWithFixedDelay(
            {
                if (owner.isInterrupted) stop(StopReason.INTERRUPTED)
            },
            CANCELLATION_POLL_MILLIS,
            CANCELLATION_POLL_MILLIS,
            TimeUnit.MILLISECONDS
        )

        fun checkActive(cause: Throwable? = null) {
            if (owner.isInterrupted || stopped.get() == StopReason.INTERRUPTED) {
                throw CancellationException("HTTP request interrupted").apply {
                    if (cause != null) initCause(cause)
                }
            }
            if (stopped.get() == StopReason.DEADLINE || endsAt - System.nanoTime() <= 0L) {
                throw SocketTimeoutException("Request deadline exceeded").apply {
                    if (cause != null) initCause(cause)
                }
            }
        }

        fun socketTimeoutMillis(): Int {
            checkActive()
            val remaining = endsAt - System.nanoTime()
            if (remaining <= 0L) {
                throw SocketTimeoutException("Request deadline exceeded")
            }
            // A zero socket timeout means unlimited, so round upward.
            return ((remaining + 999_999L) / 1_000_000L)
                .coerceIn(1L, Int.MAX_VALUE.toLong())
                .toInt()
        }

        fun attach(connection: HttpURLConnection) {
            activeConnection.set(connection)
            // Covers a deadline/cancellation racing with connection publication.
            checkActive()
        }

        fun release(connection: HttpURLConnection) {
            if (activeConnection.compareAndSet(connection, null)) {
                disconnect(connection)
            }
        }

        private fun stop(reason: StopReason) {
            if (stopped.compareAndSet(null, reason)) {
                deadlineTask.cancel(false)
                cancellationTask.cancel(false)
                activeConnection.getAndSet(null)?.let { connection ->
                    disconnectPool.execute { disconnect(connection) }
                }
            }
        }

        override fun close() {
            deadlineTask.cancel(false)
            cancellationTask.cancel(false)
            activeConnection.getAndSet(null)?.let(::disconnect)
        }

        private fun disconnect(connection: HttpURLConnection) {
            try {
                connection.disconnect()
            } catch (_: Exception) {
                // Cleanup must not replace the transport or cancellation failure.
            }
        }
    }

    /**
     * Checks resource presence without downloading its body.
     * A 404 means absent; other unsuccessful responses remain actionable errors.
     */
    @Throws(IOException::class)
    fun resourceIsPresent(
        url: String,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false
    ): Boolean {
        return try {
            exchange(url, userAgent, timeoutMs, allowHttp, "HEAD") { _, _ -> true }
        } catch (failure: HttpStatusException) {
            if (failure.statusCode != 404) throw failure
            false
        }
    }

    /** Retains the existing callable signature for source and binary consumers. */
    @Throws(IOException::class)
    fun headExists(
        url: String,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false
    ): Boolean = resourceIsPresent(url, userAgent, timeoutMs, allowHttp)

    fun headOk(
        url: String,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false
    ): Boolean {
        return try {
            resourceIsPresent(url, userAgent, timeoutMs, allowHttp)
        } catch (_: IOException) {
            false
        }
    }

    internal fun retryAfterSeconds(value: String?): Long? {
        if (value == null) return null
        val advice = value.trim()
        if (advice.isEmpty()) return null

        val seconds = advice.toLongOrNull()
        if (seconds != null) {
            return if (seconds >= 0L) seconds else null
        }

        val retryAt = try {
            ZonedDateTime.parse(advice, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toEpochSecond()
        } catch (_: DateTimeParseException) {
            return null
        }
        return (retryAt - Instant.now().epochSecond).coerceAtLeast(0L)
    }

    @Throws(IOException::class)
    fun getBytes(
        url: String,
        maxBytes: Int,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false,
        allowedHosts: Set<String>? = null
    ): ByteArray = getBytesInternal(
        url = url,
        maxBytes = maxBytes,
        userAgent = userAgent,
        timeoutMs = timeoutMs,
        allowHttp = allowHttp,
        allowedHosts = allowedHosts
    )

    @Throws(IOException::class)
    internal fun getBytesInternal(
        url: String,
        maxBytes: Int,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false,
        allowedHosts: Set<String>? = null,
        cookieHeaderProvider: ((URL) -> String?)? = null,
        onSetCookies: ((URL, List<String>) -> Unit)? = null
    ): ByteArray {
        if (maxBytes <= 0 || timeoutMs <= 0) {
            throw IOException("Invalid request bounds")
        }
        return exchange(
            address = url,
            agent = userAgent,
            durationMillis = timeoutMs,
            cleartextAllowed = allowHttp,
            method = "GET",
            permittedHosts = allowedHosts,
            cookieHeaderProvider = cookieHeaderProvider,
            onSetCookies = onSetCookies
        ) { channel, window ->
            readLimitedBody(channel, maxBytes, window)
        }
    }

    data class IcyProbeSample(
        val metaInt: Int,
        val icyName: String?,
        val rawMetadataBlock: String?
    )

    @Throws(IOException::class)
    fun probeIcyMetadata(
        url: String,
        userAgent: String,
        timeoutMs: Int = 3500,
        allowHttp: Boolean = true
    ): IcyProbeSample {
        return exchange(
            address = url,
            agent = userAgent,
            durationMillis = timeoutMs,
            cleartextAllowed = allowHttp,
            method = "GET",
            extraHeaders = mapOf("Icy-MetaData" to "1")
        ) { channel, window ->
            val metaInt = channel.getHeaderField("icy-metaint")?.trim()?.toIntOrNull() ?: 0
            val icyName = channel.getHeaderField("icy-name")?.trim()?.takeIf { it.isNotEmpty() }
            if (metaInt !in 1..65536) {
                return@exchange IcyProbeSample(metaInt = metaInt, icyName = icyName, rawMetadataBlock = null)
            }
            val rawBlock = runCatching {
                channel.inputStream.use { input ->
                    val skipBuf = ByteArray(4096)
                    var remaining = metaInt
                    while (remaining > 0) {
                        window.checkActive()
                        val read = input.read(skipBuf, 0, minOf(skipBuf.size, remaining))
                        if (read <= 0) return@use null
                        remaining -= read
                    }
                    window.checkActive()
                    val lenByte = input.read()
                    if (lenByte <= 0) return@use null
                    val metaLen = (lenByte and 0xFF) * 16
                    if (metaLen !in 1..4080) return@use null
                    val metaBuf = ByteArray(metaLen)
                    var offset = 0
                    while (offset < metaLen) {
                        window.checkActive()
                        val read = input.read(metaBuf, offset, metaLen - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    if (offset == 0) null else String(metaBuf, 0, offset, Charsets.UTF_8)
                }
            }.getOrNull()
            IcyProbeSample(metaInt = metaInt, icyName = icyName, rawMetadataBlock = rawBlock)
        }
    }

    @Throws(IOException::class)
    fun getText(
        url: String,
        maxBytes: Int,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false
    ): String = getTextWithCookies(
        url = url,
        maxBytes = maxBytes,
        userAgent = userAgent,
        timeoutMs = timeoutMs,
        allowHttp = allowHttp
    )

    @Throws(IOException::class)
    internal fun getTextWithCookies(
        url: String,
        maxBytes: Int,
        userAgent: String,
        timeoutMs: Int = 8000,
        allowHttp: Boolean = false,
        cookieHeaderProvider: ((URL) -> String?)? = null,
        onSetCookies: ((URL, List<String>) -> Unit)? = null
    ): String {
        val bytes = getBytesInternal(
            url = url,
            maxBytes = maxBytes,
            userAgent = userAgent,
            timeoutMs = timeoutMs,
            allowHttp = allowHttp,
            cookieHeaderProvider = cookieHeaderProvider,
            onSetCookies = onSetCookies
        )
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }

    internal fun checkedUrl(
        raw: String,
        allowHttp: Boolean,
        allowedHosts: Set<String>? = null
    ): URL {
        if (raw.length > ADDRESS_CHARACTER_LIMIT) throw IOException("URL too long")

        val address = try {
            URI(raw)
        } catch (failure: Exception) {
            throw IOException("Invalid URL", failure)
        }

        validateTransport(address, allowHttp)
        validateAuthority(address)
        validateHostScope(address, allowedHosts)

        return try {
            address.toURL()
        } catch (failure: Exception) {
            throw IOException("Invalid URL", failure)
        }
    }

    internal fun redirectTarget(
        current: URL,
        location: String,
        allowHttp: Boolean,
        allowedHosts: Set<String>? = null
    ): URL {
        val resolvedAddress = try {
            current.toURI().resolve(location).toString()
        } catch (failure: Exception) {
            throw IOException("Invalid redirect", failure)
        }

        val destination = checkedUrl(resolvedAddress, allowHttp, allowedHosts)
        if (current.protocol == "https" && destination.protocol != "https") {
            throw IOException("HTTPS downgrade denied")
        }
        return destination
    }

    private fun validateTransport(address: URI, cleartextAllowed: Boolean) {
        if (address.scheme.equals("https", ignoreCase = true)) return
        if (cleartextAllowed && address.scheme.equals("http", ignoreCase = true)) return
        throw IOException("HTTPS required")
    }

    private fun validateAuthority(address: URI) {
        val host = address.host
        val port = address.port
        if (host.isNullOrBlank() ||
            address.rawUserInfo != null ||
            address.rawFragment != null ||
            port !in -1..65535 ||
            port == 0
        ) {
            throw IOException("Invalid URL authority")
        }
    }

    private fun validateHostScope(address: URI, permittedHosts: Set<String>?) {
        if (permittedHosts == null) return

        val host = address.host.lowercase(Locale.ROOT)
        val hostAccepted = permittedHosts.any { it.equals(host, ignoreCase = true) }
        val defaultHttpsPort = address.port == -1 || address.port == 443
        val encrypted = address.scheme.equals("https", ignoreCase = true)

        if (!hostAccepted || !defaultHttpsPort || !encrypted) {
            throw IOException("URL host is not allowed")
        }
    }

    private fun readLimitedBody(
        channel: HttpURLConnection,
        byteAllowance: Int,
        window: RequestWindow
    ): ByteArray {
        window.checkActive()
        if (channel.contentLengthLong > byteAllowance) {
            throw IOException("Response too large")
        }

        return channel.inputStream.use { source ->
            val collected = ByteArrayOutputStream(minOf(byteAllowance, COPY_BUFFER_BYTES))
            val chunk = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                channel.readTimeout = window.socketTimeoutMillis()
                val received = source.read(chunk)
                window.checkActive()
                if (received < 0) break
                if (received > byteAllowance - collected.size()) {
                    throw IOException("Response too large")
                }
                collected.write(chunk, 0, received)
            }
            collected.toByteArray()
        }
    }

    private fun prepareRequest(
        channel: HttpURLConnection,
        agent: String,
        socketTimeout: Int,
        method: String
    ) {
        channel.connectTimeout = socketTimeout
        channel.readTimeout = socketTimeout
        channel.requestMethod = method
        channel.instanceFollowRedirects = false
        channel.setRequestProperty("User-Agent", agent)
        channel.setRequestProperty("Accept-Encoding", "identity")
        channel.useCaches = false
    }

    private fun <T> exchange(
        address: String,
        agent: String,
        durationMillis: Int,
        cleartextAllowed: Boolean,
        method: String,
        permittedHosts: Set<String>? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        cookieHeaderProvider: ((URL) -> String?)? = null,
        onSetCookies: ((URL, List<String>) -> Unit)? = null,
        receive: (HttpURLConnection, RequestWindow) -> T
    ): T {
        if (durationMillis <= 0) throw IOException("Invalid timeout")

        val window = RequestWindow(durationMillis)
        try {
            window.checkActive()
            var destination = checkedUrl(address, cleartextAllowed, permittedHosts)
            var redirectsLeft = REDIRECT_ALLOWANCE

            while (true) {
                window.checkActive()
                val channel = destination.openConnection() as HttpURLConnection
                try {
                    window.attach(channel)
                    prepareRequest(channel, agent, window.socketTimeoutMillis(), method)
                    for ((headerName, headerValue) in extraHeaders) {
                        channel.setRequestProperty(headerName, headerValue)
                    }
                    cookieHeaderProvider?.invoke(destination)?.takeIf { it.isNotBlank() }?.let { cookieHeader ->
                        channel.setRequestProperty("Cookie", cookieHeader)
                    }

                    val response = channel.responseCode
                    window.checkActive()
                    if (onSetCookies != null && (response in 200..299 || response in redirectCodes)) {
                        val setCookies = channel.headerFields.entries
                            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                            .flatMap { it.value.orEmpty() }
                            .filter { it.isNotBlank() }
                        if (setCookies.isNotEmpty()) {
                            onSetCookies(destination, setCookies)
                        }
                    }
                    if (response !in redirectCodes) {
                        if (response !in 200..299) {
                            throw HttpStatusException(
                                response,
                                retryAfterSeconds(channel.getHeaderField("Retry-After"))
                            )
                        }
                        val result = receive(channel, window)
                        window.checkActive()
                        return result
                    }

                    if (redirectsLeft == 0) throw IOException("Too many redirects")
                    redirectsLeft--
                    val nextAddress = channel.getHeaderField("Location")
                        ?: throw IOException("Missing redirect target")
                    destination = redirectTarget(
                        destination,
                        nextAddress,
                        cleartextAllowed,
                        permittedHosts
                    )
                    window.checkActive()
                } finally {
                    window.release(channel)
                }
            }
        } catch (failure: Exception) {
            // A disconnect may surface as EOF or a generic socket exception.
            // Preserve the actual reason the watchdog stopped this call.
            window.checkActive(failure)
            throw failure
        } finally {
            window.close()
        }
    }
}
